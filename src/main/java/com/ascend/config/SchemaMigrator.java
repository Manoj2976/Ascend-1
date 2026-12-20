package com.ascend.config;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;

/**
 * Idempotent additive schema migration for columns/tables added after the
 * first production deploy.
 *
 * Hibernate's ddl-auto:update cannot add a NOT NULL column without a database
 * default to a table that already has rows: the ALTER fails, Hibernate logs
 * it and carries on, and every later query touching the column blows up
 * (production, 2026-12-19: "column us1_0.class_reminder_lead_min does not
 * exist"). So the new columns are added here with defaults, backfilled, and
 * only then constrained NOT NULL. Every statement is safe to re-run on each
 * startup.
 *
 * Runs in @PostConstruct (during bean creation, before the web server serves
 * requests) after Hibernate's own DDL, and ReminderScheduler @DependsOn this
 * bean so its first cache refresh can never race the migration.
 */
@Component
@DependsOn("entityManagerFactory")
@Slf4j
public class SchemaMigrator {
    private final JdbcTemplate jdbc;

    public SchemaMigrator(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    @PostConstruct
    public void migrate() {
        // user_settings: class-reminder columns (NOT NULL, need defaults for existing rows)
        jdbc.execute("ALTER TABLE user_settings ADD COLUMN IF NOT EXISTS "
                + "class_reminders_enabled BOOLEAN NOT NULL DEFAULT TRUE");
        jdbc.execute("ALTER TABLE user_settings ADD COLUMN IF NOT EXISTS "
                + "class_reminder_lead_min INTEGER NOT NULL DEFAULT 30");
        // In case a partial earlier attempt left them nullable / without defaults:
        jdbc.update("UPDATE user_settings SET class_reminders_enabled = TRUE "
                + "WHERE class_reminders_enabled IS NULL");
        jdbc.update("UPDATE user_settings SET class_reminder_lead_min = 30 "
                + "WHERE class_reminder_lead_min IS NULL");
        jdbc.execute("ALTER TABLE user_settings ALTER COLUMN class_reminders_enabled SET DEFAULT TRUE");
        jdbc.execute("ALTER TABLE user_settings ALTER COLUMN class_reminders_enabled SET NOT NULL");
        jdbc.execute("ALTER TABLE user_settings ALTER COLUMN class_reminder_lead_min SET DEFAULT 30");
        jdbc.execute("ALTER TABLE user_settings ALTER COLUMN class_reminder_lead_min SET NOT NULL");

        // user_data: holiday dates (nullable JSON; NULL = no holidays, old clients keep working)
        jdbc.execute("ALTER TABLE user_data ADD COLUMN IF NOT EXISTS holidays_json TEXT");

        // users: email_verified is nullable by design (NULL = legacy account, treated as verified)
        jdbc.execute("ALTER TABLE users ADD COLUMN IF NOT EXISTS email_verified BOOLEAN");

        // users: token_version (password reset increments it to invalidate
        // existing JWTs). NOT NULL needs a default for existing rows.
        jdbc.execute("ALTER TABLE users ADD COLUMN IF NOT EXISTS "
                + "token_version INTEGER NOT NULL DEFAULT 0");
        jdbc.update("UPDATE users SET token_version = 0 WHERE token_version IS NULL");
        jdbc.execute("ALTER TABLE users ALTER COLUMN token_version SET DEFAULT 0");
        jdbc.execute("ALTER TABLE users ALTER COLUMN token_version SET NOT NULL");

        // email_verification_tokens: new table in the upgrade; Hibernate creates it,
        // but keep an idempotent definition so a partial DDL failure cannot strand OTP.
        jdbc.execute("CREATE TABLE IF NOT EXISTS email_verification_tokens ("
                + "id UUID PRIMARY KEY, "
                + "user_id UUID NOT NULL, "
                + "token_hash VARCHAR(64) NOT NULL UNIQUE, "
                + "code_hash VARCHAR(128), "
                + "purpose VARCHAR(32), "
                + "attempts INTEGER NOT NULL DEFAULT 0, "
                + "expires_at TIMESTAMP WITH TIME ZONE NOT NULL, "
                + "used_at TIMESTAMP WITH TIME ZONE, "
                + "created_at TIMESTAMP WITH TIME ZONE NOT NULL)");
        jdbc.execute("ALTER TABLE email_verification_tokens ADD COLUMN IF NOT EXISTS code_hash VARCHAR(128)");
        // OTP code hashes upgraded SHA-256 -> SHA-512 (128 hex chars):
        // widen existing columns; legacy 64-char hashes remain valid.
        jdbc.execute("ALTER TABLE email_verification_tokens ALTER COLUMN code_hash TYPE VARCHAR(128)");
        jdbc.execute("ALTER TABLE email_verification_tokens ADD COLUMN IF NOT EXISTS purpose VARCHAR(32)");
        jdbc.execute("ALTER TABLE email_verification_tokens ADD COLUMN IF NOT EXISTS "
                + "attempts INTEGER NOT NULL DEFAULT 0");
        jdbc.update("UPDATE email_verification_tokens SET attempts = 0 WHERE attempts IS NULL");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_email_verification_tokens_user "
                + "ON email_verification_tokens (user_id)");

        // class_reminder_logs: new table in the upgrade, same reasoning.
        jdbc.execute("CREATE TABLE IF NOT EXISTS class_reminder_logs ("
                + "id VARCHAR(255) PRIMARY KEY, "
                + "user_id UUID NOT NULL, "
                + "log_day DATE NOT NULL, "
                + "sent_at TIMESTAMP WITH TIME ZONE NOT NULL)");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_clog_day ON class_reminder_logs (log_day)");

        log.info("Schema migration check complete");
    }
}
