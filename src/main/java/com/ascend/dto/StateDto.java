package com.ascend.dto;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.Map;

/**
 * Whole account in the same shape the React app keeps in localStorage. Used for sync, backup and migration.
 * <p>
 * {@code revision}: on export it is the server's current revision. On import it is the revision the client's
 * copy was based on; if it is not the server's current one the import is refused with 409 so that a stale
 * device cannot overwrite newer data. Leave it out to overwrite unconditionally.
 * <p>
 * Size caps are generous abuse bounds (years of daily entries), enforced on
 * import via {@code @Valid} and again in StateService.validateSizes (which
 * also covers the cross-item totals bean validation cannot express).
 * Export is unaffected: validation only runs on validated input.
 */
public record StateDto(
        @Size(max = 5000) List<@Valid TaskDto> tasks,
        @Size(max = 5000) List<@Valid GoalDto> goals,
        @Size(max = 10000) Map<String, JournalDto> journal,
        @Size(max = 5000) List<ApplicationDto> applications,
        @Size(max = 10000) Map<String, Integer> focus,
        SettingsDto settings,
        JsonNode timetable,
        @Size(max = 1000) List<String> holidays,
        JsonNode diet,
        Long revision) {
}
