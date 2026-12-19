package com.ascend.repo;

import com.ascend.domain.EmailVerificationToken;
import com.ascend.domain.EmailVerificationToken.Purpose;
import com.ascend.domain.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface EmailVerificationTokenRepository extends JpaRepository<EmailVerificationToken, UUID> {
    Optional<EmailVerificationToken> findByTokenHash(String tokenHash);

    List<EmailVerificationToken> findByUser(User user);

    Optional<EmailVerificationToken> findFirstByUserOrderByCreatedAtDesc(User user);

    Optional<EmailVerificationToken> findFirstByUserAndUsedAtIsNullOrderByCreatedAtDesc(User user);

    long countByUserAndCreatedAtAfter(User user, Instant after);

    // Purpose-scoped variants. Legacy rows have purpose = null and count as
    // EMAIL_VERIFICATION, so signup challenges issued before login OTP
    // existed keep working and are still superseded correctly.
    @Query("select t from EmailVerificationToken t where t.user = :user "
            + "and (t.purpose = :purpose or (:purpose = com.ascend.domain.EmailVerificationToken.Purpose.EMAIL_VERIFICATION and t.purpose is null)) "
            + "order by t.createdAt desc")
    List<EmailVerificationToken> findByUserAndPurposeOrderByCreatedAtDesc(@Param("user") User user, @Param("purpose") Purpose purpose);

    @Query("select count(t) from EmailVerificationToken t where t.user = :user and t.createdAt > :after "
            + "and (t.purpose = :purpose or (:purpose = com.ascend.domain.EmailVerificationToken.Purpose.EMAIL_VERIFICATION and t.purpose is null))")
    long countByUserAndPurposeAndCreatedAtAfter(@Param("user") User user, @Param("purpose") Purpose purpose, @Param("after") Instant after);

    /** Supersede every still-usable challenge for this user (only the newest works). */
    @Modifying(flushAutomatically = true)
    @Query("update EmailVerificationToken t set t.usedAt = :now where t.user = :user and t.usedAt is null")
    int invalidateUnusedForUser(@Param("user") User user, @Param("now") Instant now);

    /** Supersede still-usable challenges of one purpose only. */
    @Modifying(flushAutomatically = true)
    @Query("update EmailVerificationToken t set t.usedAt = :now where t.user = :user and t.usedAt is null "
            + "and (t.purpose = :purpose or (:purpose = com.ascend.domain.EmailVerificationToken.Purpose.EMAIL_VERIFICATION and t.purpose is null))")
    int invalidateUnusedForUserAndPurpose(@Param("user") User user, @Param("purpose") Purpose purpose, @Param("now") Instant now);
}
