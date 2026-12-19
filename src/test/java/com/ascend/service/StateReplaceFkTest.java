package com.ascend.service;

import com.ascend.dto.GoalDto;
import com.ascend.dto.StateDto;
import com.ascend.dto.TaskDto;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Production (Postgres, schema created long ago) has plain FKs from
 * task_done_dates / goal_logs to their parents — no ON DELETE CASCADE —
 * while Hibernate's fresh H2 schema cascades. Recreate the production FKs
 * so a state replace that bulk-deletes parents before children fails here
 * exactly as it did in production (SQLState 23503, 2026-12-19).
 */
@SpringBootTest
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class StateReplaceFkTest {
    @Autowired StateService state;
    @Autowired JdbcTemplate jdbc;

    private void makeFkNonCascading(String table, String column, String parent) {
        List<String> names = jdbc.queryForList(
                "select constraint_name from information_schema.table_constraints "
                        + "where lower(table_name) = ? and constraint_type = 'FOREIGN KEY'",
                String.class, table);
        for (String name : names) {
            jdbc.execute("alter table " + table + " drop constraint \"" + name + "\"");
        }
        jdbc.execute("alter table " + table + " add constraint fk_" + table
                + " foreign key (" + column + ") references " + parent + "(id)");
    }

    private StateDto stateWith(String taskId, String goalId, Long revision) {
        return new StateDto(
                List.of(new TaskDto(taskId, "Attendance", "2026-12-01", "21:00", "Personal",
                        "daily", "", "", List.of("2026-12-18", "2026-12-19"))),
                List.of(new GoalDto(goalId, "DAILY", "DSA", "problems", 3, 0, "", "", "",
                        Map.of("2026-12-19", 2))),
                Map.of(), List.of(), Map.of(), null, null, List.of("2026-12-19"), null, revision);
    }

    @Test
    void replaceDeletesDoneDatesAndGoalLogsBeforeTheirParents() {
        makeFkNonCascading("task_done_dates", "task_id", "tasks");
        makeFkNonCascading("goal_logs", "goal_id", "goals");

        UUID userId = UUID.randomUUID();
        String taskId = UUID.randomUUID().toString();
        String goalId = UUID.randomUUID().toString();

        StateDto saved = state.replace(userId, stateWith(taskId, goalId, null));
        // Prove the recreated FKs really are non-cascading, like production:
        // a raw parent delete must be refused while child rows exist.
        org.junit.jupiter.api.Assertions.assertThrows(
                org.springframework.dao.DataIntegrityViolationException.class,
                () -> jdbc.update("delete from tasks where id = ?", UUID.fromString(taskId)));
        org.junit.jupiter.api.Assertions.assertThrows(
                org.springframework.dao.DataIntegrityViolationException.class,
                () -> jdbc.update("delete from goals where id = ?", UUID.fromString(goalId)));
        assertEquals(2, saved.tasks().get(0).doneDates().size());
        assertEquals(1, saved.goals().get(0).logs().size());

        // Second sync (e.g. marking a holiday) replaces everything again:
        // this is the delete that violated the FK in production.
        StateDto again = state.replace(userId, stateWith(taskId, goalId, saved.revision()));
        assertEquals(taskId, again.tasks().get(0).id());
        assertEquals(2, again.tasks().get(0).doneDates().size());
        assertEquals(goalId, again.goals().get(0).id());
        assertEquals(2, again.goals().get(0).logs().get("2026-12-19"));
        assertEquals(List.of("2026-12-19"), again.holidays());

        // Third sync removes the task/goal entirely: parent rows with
        // done-dates/logs must still delete cleanly under the production FKs.
        StateDto emptied = state.replace(userId, new StateDto(
                List.of(), List.of(), Map.of(), List.of(), Map.of(), null, null,
                List.of("2026-12-19"), null, again.revision()));
        assertEquals(0, emptied.tasks().size());
        assertEquals(0, emptied.goals().size());
        assertEquals(0, jdbc.queryForObject("select count(*) from task_done_dates", Integer.class));
        assertEquals(0, jdbc.queryForObject("select count(*) from goal_logs", Integer.class));
    }
}
