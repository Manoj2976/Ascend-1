package com.ascend.repo;

import com.ascend.domain.Goal;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface GoalRepository extends JpaRepository<Goal, UUID> {
    List<Goal> findByUserId(UUID userId);

    Optional<Goal> findByIdAndUserId(UUID id, UUID userId);

    /** Native bulk delete: no managed-entity/collection flush ordering involved. */
    @Modifying
    @Query(value = "delete from goals where user_id = :userId", nativeQuery = true)
    int deleteByUserId(@Param("userId") UUID userId);

    /** Same child-first rule as task_done_dates: goal_logs FK has no cascade in production. */
    @Modifying
    @Query(value = "delete from goal_logs where goal_id in "
            + "(select id from goals where user_id = :userId)", nativeQuery = true)
    int deleteLogsByUserId(@Param("userId") UUID userId);

    @Modifying
    @Query("update Goal g set g.parentId = null where g.userId = :userId and g.parentId = :parentId")
    int clearParent(@Param("userId") UUID userId, @Param("parentId") UUID parentId);
}
