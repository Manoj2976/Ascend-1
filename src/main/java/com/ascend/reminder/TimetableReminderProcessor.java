package com.ascend.reminder;

import com.ascend.domain.ClassReminderLog;
import com.ascend.domain.UserData;
import com.ascend.domain.UserSettings;
import com.ascend.notify.TelegramService;
import com.ascend.repo.ClassReminderLogRepository;
import com.ascend.repo.UserDataRepository;
import com.ascend.service.SettingsService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Telegram heads-up before timetable classes: once per class occurrence, in the
 * window [start - leadMin, start), in the user's time zone (Asia/Kolkata by
 * default). The timetable itself is the JSON the React app syncs into
 * {@code user_data.timetable_json}: entries of
 * {@code {id, day (0=Sun..6=Sat), title, kind, start/end "HH:mm", place, notes}}.
 *
 * <p>Only Class and Lab entries are announced (Study/Practice/Break/Other are
 * personal blocks). A {@link ClassReminderLog} row is written only after a
 * successful Telegram send, so scheduler ticks and restarts never resend, and
 * a failed send is retried on the next tick while the class is still ahead.
 * When Telegram is not configured or the user has not linked a chat, this is
 * a quiet no-op.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class TimetableReminderProcessor {
    private static final Set<String> ANNOUNCED_KINDS = Set.of("Class", "Lab");
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("h:mm a");

    private final UserDataRepository userData;
    private final ClassReminderLogRepository logs;
    private final TelegramService telegram;
    private final ObjectMapper json;

    /** One parsed timetable entry, held by the scheduler cache between refreshes. */
    public record Entry(int day, String id, String title, String kind, LocalTime start, LocalTime end,
                        String place, String notes) {}

    /** Occurrence keys already announced (or found in the DB), so ticks never re-query the log table. */
    private final Set<String> announced = ConcurrentHashMap.newKeySet();

    /** Called on cache refresh; the next due check re-reads the DB log once, preserving restart dedup. */
    public void clearAnnouncedCache() {
        announced.clear();
    }

    /** Parse the synced timetable JSON once per refresh instead of once per tick. */
    public List<Entry> parseEntries(String timetableJson) {
        if (timetableJson == null || timetableJson.isBlank()) return List.of();
        JsonNode entries;
        try {
            entries = json.readTree(timetableJson);
        } catch (Exception e) {
            return List.of();
        }
        if (!entries.isArray()) return List.of();
        java.util.ArrayList<Entry> out = new java.util.ArrayList<>();
        for (JsonNode e : entries) {
            LocalTime start = parseTime(e.path("start").asText(null));
            if (start == null) continue;
            out.add(new Entry(e.path("day").asInt(-1), e.path("id").asText("").trim(),
                    e.path("title").asText("").trim(), e.path("kind").asText("Class"), start,
                    parseTime(e.path("end").asText(null)), e.path("place").asText("").trim(),
                    e.path("notes").asText("").trim()));
        }
        return List.copyOf(out);
    }

    /** Parse synced holiday date keys ("2026-12-19"); junk/blank means no holidays. */
    public Set<LocalDate> parseHolidays(String holidaysJson) {
        if (holidaysJson == null || holidaysJson.isBlank()) return Set.of();
        try {
            JsonNode arr = json.readTree(holidaysJson);
            if (!arr.isArray()) return Set.of();
            java.util.HashSet<LocalDate> out = new java.util.HashSet<>();
            for (JsonNode n : arr) {
                try { out.add(LocalDate.parse(n.asText("").trim())); } catch (Exception ignored) { /* skip junk */ }
            }
            return Set.copyOf(out);
        } catch (Exception e) {
            return Set.of();
        }
    }

    /** Direct (uncached) entry point, kept for tests/callers without a snapshot. */
    public int processUser(UserSettings s, Instant nowInstant) {
        if (!s.isClassRemindersEnabled()) return 0;
        UserData data = userData.findById(s.getUserId()).orElse(null);
        return processUser(s, nowInstant,
                parseEntries(data == null ? null : data.getTimetableJson()),
                parseHolidays(data == null ? null : data.getHolidaysJson()));
    }

    /** Cached entry point used by the scheduler: local time checks only, DB only when a class is due. */
    public int processUser(UserSettings s, Instant nowInstant, List<Entry> entries) {
        return processUser(s, nowInstant, entries, Set.of());
    }

    /** As above, plus holiday dates: no class/lab heads-up is sent on a holiday. */
    public int processUser(UserSettings s, Instant nowInstant, List<Entry> entries, Set<LocalDate> holidays) {
        if (!s.isClassRemindersEnabled()) return 0;
        String chat = s.getTelegramChatId();
        if (!telegram.enabled() || chat == null || chat.isBlank()) return 0;
        if (entries.isEmpty()) return 0;

        ZoneId zone = SettingsService.zoneOf(s);
        ZonedDateTime now = nowInstant.atZone(zone);
        LocalDate today = now.toLocalDate();
        if (holidays != null && holidays.contains(today)) return 0; // holiday: no class notifications
        int todayDow = today.getDayOfWeek().getValue() % 7; // Mon=1..Sat=6, Sun=0, as the frontend stores it
        int leadMin = Math.min(180, Math.max(1, s.getClassReminderLeadMin()));
        int sent = 0;

        for (Entry e : entries) {
            if (e.day() != todayDow) continue;
            String kind = e.kind();
            if (!ANNOUNCED_KINDS.contains(kind)) continue;
            LocalTime start = e.start();

            ZonedDateTime startsAt = today.atTime(start).atZone(zone);
            if (now.isBefore(startsAt.minusMinutes(leadMin)) || !now.isBefore(startsAt)) continue;

            String key = key(s, today, e, start, leadMin);
            if (announced.contains(key)) continue;
            if (logs.existsById(key)) { // announced before a restart / earlier refresh
                announced.add(key);
                continue;
            }

            String title = e.title();
            if (title.isEmpty()) title = kind;
            long minsUntil = Math.max(1, (long) Math.ceil(Duration.between(now, startsAt).toSeconds() / 60.0));
            StringBuilder text = new StringBuilder()
                    .append("📚 ").append(kind).append(" in ").append(minsUntil).append(" min: ").append(title)
                    .append("\n🕘 ").append(startsAt.format(CLOCK));
            LocalTime end = e.end();
            if (end != null && end.isAfter(start)) text.append(" – ").append(end.format(CLOCK));
            if (!e.place().isEmpty()) text.append("\n📍 ").append(e.place());
            if (!e.notes().isEmpty()) text.append("\n📝 ").append(e.notes());

            if (!telegram.sendText(chat, text.toString())) continue; // retry next tick, still before class

            ClassReminderLog logRow = new ClassReminderLog();
            logRow.setId(key);
            logRow.setUserId(s.getUserId());
            logRow.setDay(today);
            logRow.setSentAt(nowInstant);
            logs.save(logRow);
            announced.add(key);
            sent++;
        }
        return sent;
    }

    @Transactional
    public void cleanup(LocalDate before) {
        logs.deleteByDayBefore(before);
    }

    private static LocalTime parseTime(String t) {
        if (t == null || t.isBlank()) return null;
        try {
            return LocalTime.parse(t.trim());
        } catch (Exception ex) {
            return null;
        }
    }

    /** Stable per occurrence; hashed when a client entry id makes it too long for the column. */
    private static String key(UserSettings s, LocalDate day, Entry e, LocalTime start, int leadMin) {
        String entryId = e.id();
        if (entryId.isEmpty()) entryId = e.title() + "|" + e.kind();
        String raw = s.getUserId() + ":" + day + ":" + entryId + ":" + start + ":" + leadMin;
        if (raw.length() <= 255) return raw;
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            return raw.substring(0, 255);
        }
    }
}
