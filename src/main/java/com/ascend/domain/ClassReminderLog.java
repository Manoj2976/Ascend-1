package com.ascend.domain;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** One row per timetable occurrence already announced on Telegram, so ticks/restarts never resend it. */
@Entity
@Table(name = "class_reminder_logs", indexes = @Index(name = "idx_clog_day", columnList = "log_day"))
@Getter @Setter @NoArgsConstructor
public class ClassReminderLog {
    /** "{userId}:{yyyy-MM-dd}:{entryId}:{start}:{leadMin}" (hashed by caller if very long). */
    @Id
    @Column(length = 255)
    private String id;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "log_day", nullable = false)
    private LocalDate day;

    @Column(name = "sent_at", nullable = false)
    private Instant sentAt;
}
