package com.ascend.repo;

import com.ascend.domain.Task;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TaskRepository extends JpaRepository<Task, UUID> {
    List<Task> findByUserId(UUID userId);

    Optional<Task> findByIdAndUserId(UUID id, UUID userId);

    /** Native bulk delete: no managed-entity/collection flush ordering involved. */
    @Modifying
    @Query(value = "delete from tasks where user_id = :userId", nativeQuery = true)
    int deleteByUserId(@Param("userId") UUID userId);

    /**
     * Element-collection rows first: the production FK from task_done_dates
     * to tasks has no ON DELETE CASCADE, so a bulk parent delete can violate
     * it (SQLState 23503) — delete the children explicitly, in order.
     */
    @Modifying
    @Query(value = "delete from task_done_dates where task_id in "
            + "(select id from tasks where user_id = :userId)", nativeQuery = true)
    int deleteDoneDatesByUserId(@Param("userId") UUID userId);

    /** Tasks that have a time and could occur on {@code today}; exact recurrence is checked in Java. */
    @Query("select t from Task t where t.userId = :userId and t.time is not null and t.date <= :today "
            + "and (t.repeat <> com.ascend.domain.Repeat.NONE or t.date = :today)")
    List<Task> findReminderCandidates(@Param("userId") UUID userId, @Param("today") LocalDate today);

    /** Cache-refresh variant: also covers tomorrow, so a snapshot taken before midnight still rings after it. */
    @Query("select t from Task t where t.userId = :userId and t.time is not null and t.date <= :until "
            + "and (t.repeat <> com.ascend.domain.Repeat.NONE or t.date between :today and :until)")
    List<Task> findReminderCandidatesBetween(@Param("userId") UUID userId, @Param("today") LocalDate today,
                                             @Param("until") LocalDate until);

    @Modifying
    @Query("update Task t set t.goalId = null where t.userId = :userId and t.goalId = :goalId")
    int clearGoal(@Param("userId") UUID userId, @Param("goalId") UUID goalId);
}
