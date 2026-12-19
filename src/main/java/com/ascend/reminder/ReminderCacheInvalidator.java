package com.ascend.reminder;

import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Lets write paths (state sync, settings, task edits) tell the reminder
 * scheduler "your in-memory snapshot is stale" without any database work.
 * The scheduler compares generations on each local tick and refreshes once.
 */
@Component
public class ReminderCacheInvalidator {
    private final AtomicLong generation = new AtomicLong();

    public void invalidate() {
        generation.incrementAndGet();
    }

    public long generation() {
        return generation.get();
    }
}
