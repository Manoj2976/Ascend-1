package com.ascend.reminder;

import com.ascend.domain.ReminderLog;
import com.ascend.domain.Task;
import com.ascend.domain.UserSettings;
import com.ascend.notify.NotificationService;
import com.ascend.notify.ReminderMessage;
import com.ascend.repo.ReminderLogRepository;
import com.ascend.repo.TaskRepository;
import com.ascend.service.SettingsService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The reminder rule, for one user at one instant:
 * a task is "ringing" from its due time until due + windowMin. While ringing and not ticked,
 * send a reminder immediately, then again every intervalMin. Ticking the task stops it.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ReminderProcessor {
    /** Scheduler ticks are not perfectly regular, so allow a little slack before the next repeat is "due". */
    static final long SLACK_MS = 5_000;
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("h:mm a");

    private final TaskRepository tasks;
    private final ReminderLogRepository logs;
    private final NotificationService notifications;

    /** Detached task data held by the scheduler cache; no JPA entity escapes a refresh. */
    public record TaskSnapshot(UUID id, String title, LocalDate date, java.time.LocalTime time,
                               com.ascend.domain.Repeat repeat, Set<LocalDate> doneDates) {
        public static TaskSnapshot of(Task t) {
            return new TaskSnapshot(t.getId(), t.getTitle(), t.getDate(), t.getTime(), t.getRepeat(),
                    Set.copyOf(t.getDoneDates()));
        }
    }

    private static final class LogState {
        int count;
        Instant lastNotifiedAt;
    }

    /** Dedup state loaded from the DB at most once per ringing occurrence (not once per tick). */
    private final Map<String, LogState> logStates = new ConcurrentHashMap<>();

    /** Called on cache refresh so edits that reset reminder history are picked up. */
    public void clearLogStateCache() {
        logStates.clear();
    }

    /** Direct (uncached) entry point, kept for tests/callers without a snapshot. */
    public int processUser(UserSettings s, Instant nowInstant) {
        if (!s.isNotifications()) return 0;
        LocalDate today = nowInstant.atZone(SettingsService.zoneOf(s)).toLocalDate();
        List<TaskSnapshot> candidates = tasks.findReminderCandidates(s.getUserId(), today).stream()
                .map(TaskSnapshot::of).toList();
        return processUser(s, nowInstant, candidates);
    }

    /** Cached entry point used by the scheduler: local time checks only, DB only when a reminder is due. */
    public int processUser(UserSettings s, Instant nowInstant, List<TaskSnapshot> candidates) {
        if (!s.isNotifications()) return 0; // scheduler also wakes for class-only users
        ZoneId zone = SettingsService.zoneOf(s);
        ZonedDateTime now = nowInstant.atZone(zone);
        LocalDate today = now.toLocalDate();
        long intervalMs = Math.max(1, s.getIntervalMin()) * 60_000L;
        int sent = 0;

        for (TaskSnapshot t : candidates) {
            if (!RecurrenceRules.occursOn(t.repeat(), t.date(), today) || t.doneDates().contains(today)) continue;

            ZonedDateTime due = today.atTime(t.time()).atZone(zone);
            ZonedDateTime end = due.plusMinutes(s.getWindowMin());
            if (now.isBefore(due) || now.isAfter(end)) continue; // not ringing

            String key = ReminderLog.key(t.id(), today);
            LogState log = logStates.computeIfAbsent(key, k -> {
                LogState state = new LogState();
                logs.findById(k).ifPresent(row -> {
                    state.count = row.getCount();
                    state.lastNotifiedAt = row.getLastNotifiedAt();
                });
                return state;
            });
            if (log.lastNotifiedAt != null
                    && Duration.between(log.lastNotifiedAt, nowInstant).toMillis() < intervalMs - SLACK_MS) {
                continue; // reminded recently
            }

            int attempt = log.count + 1;
            long minsLeft = Math.max(0, (long) Math.ceil(Duration.between(now, end).toSeconds() / 60.0));
            ReminderMessage msg = attempt == 1
                    ? new ReminderMessage("⏰ " + t.title(), "It's time (" + due.format(CLOCK) + "). Tick it off when you're done.",
                    "task-" + t.id(), t.id(), today)
                    : new ReminderMessage("⏰ Still pending: " + t.title(),
                    "Reminder " + attempt + " · " + minsLeft + " min left in the window",
                    "task-" + t.id(), t.id(), today);
            notifications.notifyUser(s.getUserId(), msg);

            log.count = attempt;
            log.lastNotifiedAt = nowInstant;
            ReminderLog row = new ReminderLog();
            row.setId(key);
            row.setTaskId(t.id());
            row.setDay(today);
            row.setCount(attempt);
            row.setLastNotifiedAt(nowInstant);
            logs.save(row);
            sent++;
        }
        return sent;
    }

    @Transactional
    public void cleanup(LocalDate before) {
        logs.deleteByDayBefore(before);
    }
}
