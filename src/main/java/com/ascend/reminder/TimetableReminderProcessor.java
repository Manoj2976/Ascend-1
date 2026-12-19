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
import java.util.Set;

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

    /** @return how many class reminders were sent. */
    public int processUser(UserSettings s, Instant nowInstant) {
        if (!s.isClassRemindersEnabled()) return 0;
        String chat = s.getTelegramChatId();
        if (!telegram.enabled() || chat == null || chat.isBlank()) return 0;

        String timetableJson = userData.findById(s.getUserId()).map(UserData::getTimetableJson).orElse(null);
        if (timetableJson == null || timetableJson.isBlank()) return 0;
        JsonNode entries;
        try {
            entries = json.readTree(timetableJson);
        } catch (Exception e) {
            log.warn("Timetable JSON unreadable for user {}", s.getUserId());
            return 0;
        }
        if (!entries.isArray()) return 0;

        ZoneId zone = SettingsService.zoneOf(s);
        ZonedDateTime now = nowInstant.atZone(zone);
        LocalDate today = now.toLocalDate();
        int todayDow = today.getDayOfWeek().getValue() % 7; // Mon=1..Sat=6, Sun=0, as the frontend stores it
        int leadMin = Math.min(180, Math.max(1, s.getClassReminderLeadMin()));
        int sent = 0;

        for (JsonNode e : entries) {
            if (e.path("day").asInt(-1) != todayDow) continue;
            String kind = e.path("kind").asText("Class");
            if (!ANNOUNCED_KINDS.contains(kind)) continue;
            LocalTime start = parseTime(e.path("start").asText(null));
            if (start == null) continue;

            ZonedDateTime startsAt = today.atTime(start).atZone(zone);
            if (now.isBefore(startsAt.minusMinutes(leadMin)) || !now.isBefore(startsAt)) continue;

            String key = key(s, today, e, start, leadMin);
            if (logs.existsById(key)) continue; // already announced this occurrence

            String title = e.path("title").asText("").trim();
            if (title.isEmpty()) title = kind;
            long minsUntil = Math.max(1, (long) Math.ceil(Duration.between(now, startsAt).toSeconds() / 60.0));
            StringBuilder text = new StringBuilder()
                    .append("📚 ").append(kind).append(" in ").append(minsUntil).append(" min: ").append(title)
                    .append("\n🕘 ").append(startsAt.format(CLOCK));
            LocalTime end = parseTime(e.path("end").asText(null));
            if (end != null && end.isAfter(start)) text.append(" – ").append(end.format(CLOCK));
            String place = e.path("place").asText("").trim();
            if (!place.isEmpty()) text.append("\n📍 ").append(place);
            String notes = e.path("notes").asText("").trim();
            if (!notes.isEmpty()) text.append("\n📝 ").append(notes);

            if (!telegram.sendText(chat, text.toString())) continue; // retry next tick, still before class

            ClassReminderLog logRow = new ClassReminderLog();
            logRow.setId(key);
            logRow.setUserId(s.getUserId());
            logRow.setDay(today);
            logRow.setSentAt(nowInstant);
            logs.save(logRow);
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
    private static String key(UserSettings s, LocalDate day, JsonNode e, LocalTime start, int leadMin) {
        String entryId = e.path("id").asText("").trim();
        if (entryId.isEmpty()) entryId = e.path("title").asText("") + "|" + e.path("kind").asText("");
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
