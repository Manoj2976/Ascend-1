package com.ascend.repo;

import com.ascend.domain.UserData;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface UserDataRepository extends JpaRepository<UserData, UUID> {

    /** Row lock serialising whole-state replaces for one account (see StateService.replace). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select d from UserData d where d.userId = :userId")
    Optional<UserData> findByUserIdForUpdate(@Param("userId") UUID userId);
}
