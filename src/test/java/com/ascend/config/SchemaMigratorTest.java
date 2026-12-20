package com.ascend.config;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Reproduces the 2026-12-19 production failure: existing user_settings rows
 * plus new NOT NULL columns without database defaults. The migrator must add
 * the columns with defaults, backfill, and be safe to run on every startup.
 */
class SchemaMigratorTest {

    @Test
    void addsNewColumnsWithDefaultsToExistingRowsAndIsIdempotent() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:migrator;MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        JdbcTemplate jdbc = new JdbcTemplate(ds);

        // Pre-upgrade schema with existing production-like rows.
        jdbc.execute("CREATE TABLE users (id UUID PRIMARY KEY, email VARCHAR(254) NOT NULL, "
                + "password_hash VARCHAR(255) NOT NULL, created_at TIMESTAMP WITH TIME ZONE NOT NULL)");
        jdbc.execute("CREATE TABLE user_settings (user_id UUID PRIMARY KEY, name VARCHAR(80), "
                + "theme VARCHAR(10), window_min INTEGER NOT NULL, interval_min INTEGER NOT NULL, "
                + "sound BOOLEAN, notifications BOOLEAN, streak_threshold INTEGER NOT NULL, "
                + "timezone VARCHAR(64) NOT NULL, telegram_chat_id VARCHAR(40))");
        jdbc.execute("CREATE TABLE user_data (user_id UUID PRIMARY KEY, timetable_json TEXT, "
                + "diet_json TEXT, revision BIGINT NOT NULL DEFAULT 0)");
        UUID userId = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash, created_at) VALUES (?, ?, ?, CURRENT_TIMESTAMP)",
                userId, "a@example.com", "hash");
        jdbc.update("INSERT INTO user_settings (user_id, window_min, interval_min, streak_threshold, timezone) "
                + "VALUES (?, 30, 5, 80, 'Asia/Kolkata')", userId);

        SchemaMigrator migrator = new SchemaMigrator(ds);
        migrator.migrate();
        migrator.migrate(); // second startup must be a no-op, not an error

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT class_reminders_enabled, class_reminder_lead_min FROM user_settings WHERE user_id = ?",
                userId);
        assertEquals(Boolean.TRUE, row.get("CLASS_REMINDERS_ENABLED"));
        assertEquals(30, ((Number) row.get("CLASS_REMINDER_LEAD_MIN")).intValue());

        // Holiday column added, NULL for existing rows (= no holidays).
        jdbc.update("INSERT INTO user_data (user_id, revision) VALUES (?, 0)", userId);
        assertNull(jdbc.queryForObject("SELECT holidays_json FROM user_data WHERE user_id = ?", String.class, userId));

        // token_version added with default 0 for existing rows.
        assertEquals(0, jdbc.queryForObject(
                "SELECT token_version FROM users WHERE id = ?", Integer.class, userId));

        // Legacy account: email_verified stays NULL (treated as verified).
        assertNull(jdbc.queryForObject("SELECT email_verified FROM users WHERE id = ?", Boolean.class, userId));

        // New tables exist and accept rows.
        jdbc.update("INSERT INTO class_reminder_logs (id, user_id, log_day, sent_at) "
                + "VALUES ('k', ?, CURRENT_DATE, CURRENT_TIMESTAMP)", userId);
        jdbc.update("INSERT INTO email_verification_tokens "
                + "(id, user_id, token_hash, expires_at, created_at) "
                + "VALUES (?, ?, 'h', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", UUID.randomUUID(), userId);
        assertNotNull(jdbc.queryForObject("SELECT attempts FROM email_verification_tokens", Integer.class));

        // Defaults apply to rows inserted without the new columns.
        UUID other = UUID.randomUUID();
        jdbc.update("INSERT INTO user_settings (user_id, window_min, interval_min, streak_threshold, timezone) "
                + "VALUES (?, 30, 5, 80, 'Asia/Kolkata')", other);
        assertEquals(30, jdbc.queryForObject(
                "SELECT class_reminder_lead_min FROM user_settings WHERE user_id = ?", Integer.class, other));
    }
}
