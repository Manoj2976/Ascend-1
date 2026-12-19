package com.ascend.service;

import com.ascend.dto.GoalDto;
import com.ascend.dto.JournalDto;
import com.ascend.dto.StateDto;
import com.ascend.dto.TaskDto;
import com.ascend.web.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class StateServiceCapsTest {

    private static StateDto state(List<TaskDto> tasks, List<GoalDto> goals,
                                  Map<String, JournalDto> journal, Map<String, Integer> focus) {
        return new StateDto(tasks, goals, journal, List.of(), focus, null, null, null, null);
    }

    private static TaskDto task(int doneDates) {
        return new TaskDto(null, "t", "2026-01-01", null, null, null, null, null,
                IntStream.range(0, doneDates).mapToObj(i -> "2026-01-01").toList());
    }

    private static GoalDto goal(int logs) {
        Map<String, Integer> map = IntStream.range(0, logs).boxed()
                .collect(Collectors.toMap(i -> "2026-01-01#" + i, i -> 1));
        return new GoalDto(null, "DAILY", "g", "", 1, 0, null, null, null, map);
    }

    @Test
    void normalAndNullCollectionsPass() {
        assertDoesNotThrow(() -> StateService.validateSizes(state(
                List.of(task(365)), List.of(goal(365)),
                Map.of("2026-01-01", new JournalDto(1, "a", "b", "c")),
                Map.of("2026-01-01", 120))));
        assertDoesNotThrow(() -> StateService.validateSizes(
                new StateDto(null, null, null, null, null, null, null, null, null)));
    }

    @Test
    void journalAndFocusCapsReject() {
        Map<String, JournalDto> journal = new HashMap<>();
        for (int i = 0; i < 10_001; i++) journal.put("d" + i, null);
        ApiException e = assertThrows(ApiException.class,
                () -> StateService.validateSizes(state(List.of(), List.of(), journal, Map.of())));
        assertEquals(HttpStatus.BAD_REQUEST, e.status());

        Map<String, Integer> focus = new HashMap<>();
        for (int i = 0; i < 10_001; i++) focus.put("d" + i, 1);
        assertThrows(ApiException.class,
                () -> StateService.validateSizes(state(List.of(), List.of(), Map.of(), focus)));
    }

    @Test
    void perGoalAndTotalGoalLogCapsReject() {
        assertThrows(ApiException.class,
                () -> StateService.validateSizes(state(List.of(), List.of(goal(10_001)), Map.of(), Map.of())));
        // 6 goals x 10,000 = 60,000 > 50,000 total, each individually fine.
        List<GoalDto> goals = IntStream.range(0, 6).mapToObj(i -> goal(10_000)).toList();
        assertThrows(ApiException.class,
                () -> StateService.validateSizes(state(List.of(), goals, Map.of(), Map.of())));
    }

    @Test
    void perTaskAndTotalDoneDateCapsReject() {
        assertThrows(ApiException.class,
                () -> StateService.validateSizes(state(List.of(task(10_001)), List.of(), Map.of(), Map.of())));
        List<TaskDto> tasks = new ArrayList<>();
        for (int i = 0; i < 11; i++) tasks.add(task(10_000)); // 110,000 > 100,000 total
        assertThrows(ApiException.class,
                () -> StateService.validateSizes(state(tasks, List.of(), Map.of(), Map.of())));
    }
}
