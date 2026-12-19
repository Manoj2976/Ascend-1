package com.ascend.dto;

import jakarta.validation.constraints.Size;

import java.util.Map;

public record GoalDto(
        String id,
        String type,
        String title,
        String unit,
        int target,
        int progress,
        String month,
        String deadline,
        String parentId,
        @Size(max = 10000) Map<String, Integer> logs) {
}
