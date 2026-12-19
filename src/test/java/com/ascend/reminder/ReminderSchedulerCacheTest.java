package com.ascend.reminder;

import com.ascend.domain.UserData;
import com.ascend.domain.UserSettings;
import com.ascend.notify.TelegramService;
import com.ascend.repo.TaskRepository;
import com.ascend.repo.UserDataRepository;
import com.ascend.repo.UserSettingsRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The 15-second tick must be a local time check: database reads happen only
 * on the 10-minute refresh (or after a write invalidates the cache), so an
 * always-awake backend cannot exhaust Prisma's free SQL-operation allowance.
 */
class ReminderSchedulerCacheTest {
    private final UserSettingsRepository settings = mock(UserSettingsRepository.class);
    private final TaskRepository tasks = mock(TaskRepository.class);
    private final UserDataRepository userData = mock(UserDataRepository.class);
    private final ReminderProcessor processor = mock(ReminderProcessor.class);
    private final TimetableReminderProcessor timetable = mock(TimetableReminderProcessor.class);
    private final TelegramService telegram = mock(TelegramService.class);
    private final ReminderCacheInvalidator invalidator = new ReminderCacheInvalidator();
    private final ReminderScheduler scheduler = new ReminderScheduler(
            settings, tasks, userData, processor, timetable, telegram, invalidator, 600_000);

    private final Instant t0 = Instant.parse("2026-12-19T03:00:00Z");
    private UserSettings user;

    @BeforeEach
    void setUp() {
        user = new UserSettings(UUID.randomUUID());
        user.setTimezone("Asia/Kolkata");
        user.setNotifications(true);
        user.setClassRemindersEnabled(true);
        user.setTelegramChatId("12345");
        when(settings.findByNotificationsTrueOrClassRemindersEnabledTrue()).thenReturn(List.of(user));
        when(tasks.findReminderCandidatesBetween(eq(user.getUserId()), any(LocalDate.class), any(LocalDate.class)))
                .thenReturn(List.of());
        UserData data = new UserData(user.getUserId());
        data.setTimetableJson("[]");
        when(userData.findById(user.getUserId())).thenReturn(Optional.of(data));
        when(telegram.enabled()).thenReturn(true);
        when(timetable.parseEntries("[]")).thenReturn(List.of());
    }

    @Test
    void ticksBetweenRefreshesDoNotTouchTheDatabase() {
        // 40 ticks = 10 minutes of 15-second ticks, all inside one refresh window.
        for (int i = 0; i < 40; i++) {
            scheduler.tick(t0.plusSeconds(15L * i));
        }
        verify(settings, times(1)).findByNotificationsTrueOrClassRemindersEnabledTrue();
        verify(tasks, times(1)).findReminderCandidatesBetween(any(), any(), any());
        verify(userData, times(1)).findById(user.getUserId());
        // ...while due-checks still ran locally on every tick.
        verify(processor, times(40)).processUser(eq(user), any(Instant.class), eq(List.of()));
        verify(timetable, times(40)).processUser(eq(user), any(Instant.class), eq(List.of()));
    }

    @Test
    void refreshesAfterTenMinutesAndImmediatelyAfterInvalidation() {
        scheduler.tick(t0);
        scheduler.tick(t0.plusSeconds(599));
        verify(settings, times(1)).findByNotificationsTrueOrClassRemindersEnabledTrue();

        scheduler.tick(t0.plusSeconds(600)); // refresh interval elapsed
        verify(settings, times(2)).findByNotificationsTrueOrClassRemindersEnabledTrue();

        invalidator.invalidate(); // a state/settings/task write happened
        scheduler.tick(t0.plusSeconds(615));
        verify(settings, times(3)).findByNotificationsTrueOrClassRemindersEnabledTrue();
    }
}
