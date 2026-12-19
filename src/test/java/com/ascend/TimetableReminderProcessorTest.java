package com.ascend;

import com.ascend.domain.UserData;
import com.ascend.domain.UserSettings;
import com.ascend.notify.TelegramService;
import com.ascend.reminder.TimetableReminderProcessor;
import com.ascend.repo.ClassReminderLogRepository;
import com.ascend.repo.UserDataRepository;
import com.ascend.repo.UserSettingsRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Saturday 2026-12-19, Operating Systems 9:00-10:00 AM IST (Asia/Kolkata):
 * one Telegram heads-up at 8:30 AM IST (03:00Z), never twice, never late.
 * Telegram is mocked, so nothing is really sent.
 */
@SpringBootTest
@ActiveProfiles("test")
class TimetableReminderProcessorTest {
    @Autowired TimetableReminderProcessor processor;
    @Autowired UserDataRepository userData;
    @Autowired ClassReminderLogRepository logs;
    @Autowired UserSettingsRepository settingsRepo;
    @MockBean TelegramService telegram;

    private UserSettings settings;

    @BeforeEach
    void setUp() {
        logs.deleteAll();
        userData.deleteAll();
        settingsRepo.deleteAll();

        settings = new UserSettings(UUID.randomUUID());
        settings.setTimezone("Asia/Kolkata");
        settings.setTelegramChatId("12345");
        settings.setClassRemindersEnabled(true);
        settings.setClassReminderLeadMin(30);
        settingsRepo.save(settings);

        UserData data = new UserData(settings.getUserId());
        data.setTimetableJson("""
                [{"id":"os-sat","day":6,"title":"Operating Systems","kind":"Class","start":"09:00","end":"10:00","place":"Block B, 204","notes":""},
                 {"id":"break-sat","day":6,"title":"Break","kind":"Break","start":"10:00","end":"10:15","place":"","notes":""},
                 {"id":"dsa-mon","day":1,"title":"DSA","kind":"Class","start":"09:00","end":"10:00","place":"Block A","notes":""}]
                """);
        userData.save(data);

        when(telegram.enabled()).thenReturn(true);
        when(telegram.sendText(anyString(), anyString())).thenReturn(true);
    }

    private int at(String instant) {
        return processor.processUser(settings, Instant.parse(instant));
    }

    @Test
    void staysQuietBeforeTheLeadWindow() {
        assertEquals(0, at("2026-12-19T02:59:00Z")); // 8:29 AM IST
        verify(telegram, never()).sendText(anyString(), anyString());
    }

    @Test
    void sendsOnceThirtyMinutesBeforeWithClassTimeAndPlace() {
        assertEquals(1, at("2026-12-19T03:00:05Z")); // 8:30 AM IST
        ArgumentCaptor<String> text = ArgumentCaptor.forClass(String.class);
        verify(telegram, times(1)).sendText(eq("12345"), text.capture());
        assertTrue(text.getValue().contains("Operating Systems"), text.getValue());
        assertTrue(text.getValue().contains("9:00 AM"), text.getValue());
        assertTrue(text.getValue().contains("Block B, 204"), text.getValue());

        // Later ticks in the window, and after the class starts: no resend.
        assertEquals(0, at("2026-12-19T03:10:00Z"));
        assertEquals(0, at("2026-12-19T03:29:00Z"));
        assertEquals(0, at("2026-12-19T03:45:00Z"));
        verify(telegram, times(1)).sendText(anyString(), anyString());
    }

    @Test
    void doesNotAnnounceAfterClassHasStarted() {
        assertEquals(0, at("2026-12-19T03:30:05Z")); // 9:00 AM IST, too late
        assertEquals(0, at("2026-12-19T04:00:00Z"));
        verify(telegram, never()).sendText(anyString(), anyString());
    }

    @Test
    void respectsToggleAndCustomLeadTime() {
        settings.setClassReminderLeadMin(10);
        assertEquals(0, at("2026-12-19T03:00:05Z")); // 30 min before, lead is 10
        assertEquals(1, at("2026-12-19T03:20:05Z")); // 10 min before

        logs.deleteAll();
        settings.setClassRemindersEnabled(false);
        assertEquals(0, at("2026-12-19T03:20:05Z"));
    }

    @Test
    void quietWhenTelegramNotConfiguredOrNotLinked() {
        when(telegram.enabled()).thenReturn(false);
        assertEquals(0, at("2026-12-19T03:00:05Z"));

        when(telegram.enabled()).thenReturn(true);
        settings.setTelegramChatId(null);
        assertEquals(0, at("2026-12-19T03:00:05Z"));
        verify(telegram, never()).sendText(anyString(), anyString());
    }

    @Test
    void holidaySuppressesClassReminderThatDayOnly() {
        UserData data = userData.findById(settings.getUserId()).orElseThrow();
        data.setHolidaysJson("[\"2026-12-19\"]"); // Saturday: holiday
        userData.save(data);
        assertEquals(0, at("2026-12-19T03:00:05Z")); // would normally send
        verify(telegram, never()).sendText(anyString(), anyString());

        // Removing the holiday restores reminders (same window, not yet sent).
        data.setHolidaysJson("[]");
        userData.save(data);
        assertEquals(1, at("2026-12-19T03:05:05Z"));
    }

    @Test
    void failedSendIsRetriedOnNextTick() {
        when(telegram.sendText(anyString(), anyString())).thenReturn(false);
        assertEquals(0, at("2026-12-19T03:00:05Z"));
        when(telegram.sendText(anyString(), anyString())).thenReturn(true);
        assertEquals(1, at("2026-12-19T03:01:05Z"));
        assertEquals(0, at("2026-12-19T03:02:05Z"));
    }
}
