package com.ascend.reminder;

import com.ascend.domain.UserData;
import com.ascend.domain.UserSettings;
import com.ascend.notify.TelegramService;
import com.ascend.repo.TaskRepository;
import com.ascend.repo.UserDataRepository;
import com.ascend.repo.UserSettingsRepository;
import com.ascend.service.SettingsService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.DependsOn;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Wakes up every few seconds (REMINDER_TICK_MS, default 15s) so a task due at
 * 9:00 PM is announced within seconds of 9:00 PM, but ticks are LOCAL time
 * checks against an in-memory snapshot. The database is read only on a
 * refresh (REMINDER_REFRESH_MS, default 10 minutes, or immediately after a
 * state/settings/task write invalidates the cache) and when a reminder is
 * actually due. This keeps an always-awake backend from burning Prisma
 * Postgres' free monthly SQL-operation allowance on idle polling:
 * roughly 4 statements per refresh for one user (~17k/month) instead of
 * several statements every 15 seconds (~690k/month).
 *
 * Runs on one thread, so ticks never overlap. Run a single instance of the
 * backend, or reminders will be sent once per instance.
 */
@Component
@DependsOn("schemaMigrator") // migration must add new columns before the first cache refresh queries them
@Slf4j
public class ReminderScheduler {
    private final UserSettingsRepository settings;
    private final TaskRepository tasks;
    private final UserDataRepository userData;
    private final ReminderProcessor processor;
    private final TimetableReminderProcessor timetableProcessor;
    private final TelegramService telegram;
    private final ReminderCacheInvalidator invalidator;
    private final Duration refreshInterval;

    private record UserSnapshot(UserSettings settings,
                                List<ReminderProcessor.TaskSnapshot> tasks,
                                List<TimetableReminderProcessor.Entry> timetable,
                                Set<LocalDate> holidays) {}

    private List<UserSnapshot> snapshot = List.of();
    private Instant lastRefresh = Instant.EPOCH;
    private long refreshedGeneration = -1;

    public ReminderScheduler(UserSettingsRepository settings, TaskRepository tasks, UserDataRepository userData,
                             ReminderProcessor processor, TimetableReminderProcessor timetableProcessor,
                             TelegramService telegram, ReminderCacheInvalidator invalidator,
                             @Value("${ascend.reminders.refresh-ms:600000}") long refreshMs) {
        this.settings = settings;
        this.tasks = tasks;
        this.userData = userData;
        this.processor = processor;
        this.timetableProcessor = timetableProcessor;
        this.telegram = telegram;
        this.invalidator = invalidator;
        this.refreshInterval = Duration.ofMillis(Math.max(60_000, refreshMs));
    }

    @Scheduled(fixedDelayString = "${ascend.reminders.tick-ms:15000}", initialDelayString = "${ascend.reminders.tick-ms:15000}")
    public void tick() {
        tick(Instant.now());
    }

    /** Package-visible for tests: one local tick at a fixed instant. */
    void tick(Instant now) {
        if (needsRefresh(now)) refresh(now);
        for (UserSnapshot u : snapshot) {
            try {
                processor.processUser(u.settings(), now, u.tasks());
            } catch (Exception e) {
                log.error("Reminder run failed for user {}", u.settings().getUserId(), e);
            }
            try {
                timetableProcessor.processUser(u.settings(), now, u.timetable(), u.holidays());
            } catch (Exception e) {
                log.error("Class reminder run failed for user {}", u.settings().getUserId(), e);
            }
        }
    }

    private boolean needsRefresh(Instant now) {
        return invalidator.generation() != refreshedGeneration
                || !now.isBefore(lastRefresh.plus(refreshInterval));
    }

    private void refresh(Instant now) {
        long generation = invalidator.generation();
        try {
            List<UserSettings> eligible = settings.findByNotificationsTrueOrClassRemindersEnabledTrue();
            Map<UUID, UserSnapshot> byUser = new HashMap<>();
            for (UserSettings s : eligible) {
                LocalDate today = now.atZone(SettingsService.zoneOf(s)).toLocalDate();
                List<ReminderProcessor.TaskSnapshot> taskCandidates = s.isNotifications()
                        ? tasks.findReminderCandidatesBetween(s.getUserId(), today, today.plusDays(1)).stream()
                                .map(ReminderProcessor.TaskSnapshot::of).toList()
                        : List.of();
                boolean classUseful = s.isClassRemindersEnabled() && telegram.enabled()
                        && s.getTelegramChatId() != null && !s.getTelegramChatId().isBlank();
                UserData data = classUseful ? userData.findById(s.getUserId()).orElse(null) : null;
                List<TimetableReminderProcessor.Entry> timetable = classUseful
                        ? timetableProcessor.parseEntries(data == null ? null : data.getTimetableJson())
                        : List.of();
                Set<LocalDate> holidays = classUseful
                        ? timetableProcessor.parseHolidays(data == null ? null : data.getHolidaysJson())
                        : Set.of();
                byUser.put(s.getUserId(), new UserSnapshot(s, taskCandidates, timetable, holidays));
            }
            snapshot = List.copyOf(byUser.values());
            processor.clearLogStateCache();
            timetableProcessor.clearAnnouncedCache();
            lastRefresh = now;
            refreshedGeneration = generation;
        } catch (Exception e) {
            log.error("Reminder cache refresh failed; keeping previous snapshot", e);
        }
    }

    @Scheduled(cron = "0 30 3 * * *")
    public void cleanup() {
        processor.cleanup(LocalDate.now().minusDays(3));
        timetableProcessor.cleanup(LocalDate.now().minusDays(3));
    }
}
