package com.ascend.web;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Map;

/** Ping this every ~10 minutes (UptimeRobot / cron-job.org) so Render's free tier doesn't put the scheduler to sleep. */
@RestController
public class HealthController {
    @GetMapping("/api/health")
    public Map<String, Object> health() {
        // Render injects RENDER_GIT_COMMIT; exposing the short SHA proves
        // which build is actually live (health alone cannot).
        String commit = System.getenv("RENDER_GIT_COMMIT");
        return Map.of("status", "ok", "time", Instant.now().toString(),
                "commit", commit == null || commit.isBlank() ? "dev"
                        : commit.substring(0, Math.min(7, commit.length())));
    }
}
