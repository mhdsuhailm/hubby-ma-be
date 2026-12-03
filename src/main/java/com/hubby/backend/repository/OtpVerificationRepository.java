package com.hubby.backend.repository;

import com.hubby.backend.entity.OtpVerification;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface OtpVerificationRepository
        extends JpaRepository<OtpVerification, UUID> {

    /** Newest code ever issued for a registration (used for the resend cool-down). */
    Optional<OtpVerification> findFirstByPendingRegistrationIdAndPurposeAndDeletedAtIsNullOrderByCreatedAtDesc(
            UUID pendingRegistrationId,
            String purpose);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from OtpVerification o where o.pendingRegistrationId = :registrationId and o.purpose = :purpose and o.consumedAt is null and o.deletedAt is null order by o.createdAt desc")
    List<OtpVerification> findActiveForUpdate(
            @Param("registrationId") UUID registrationId,
            @Param("purpose") String purpose);

    @Modifying
    @Query("update OtpVerification o set o.consumedAt = :now where o.pendingRegistrationId = :registrationId and o.purpose = :purpose and o.consumedAt is null and o.deletedAt is null")
    int consumeOlder(
            @Param("registrationId") UUID registrationId,
            @Param("purpose") String purpose,
            @Param("now") Instant now);

    /** See PendingRegistrationRepository#lockIdentity for why this is a sub-select. */
    @Query(value = "select 1 from (select pg_advisory_xact_lock(hashtext(:destination))) as locked", nativeQuery = true)
    Integer lockDestination(@Param("destination") String destination);

    long countByDestinationAndPurposeAndCreatedAtAfterAndDeletedAtIsNull(
            String destination,
            String purpose,
            Instant since);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from OtpVerification o where o.userId = :userId and o.purpose = :purpose and o.consumedAt is null and o.deletedAt is null order by o.createdAt desc")
    List<OtpVerification> findActiveForUserUpdate(@Param("userId") UUID userId, @Param("purpose") String purpose);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from OtpVerification o where o.resetTicketHash = :ticketHash and o.purpose = 'password_reset' and o.consumedAt is null and o.deletedAt is null")
    Optional<OtpVerification> findResetTicketForUpdate(@Param("ticketHash") String ticketHash);

    @Modifying
    @Query("update OtpVerification o set o.consumedAt = :now where o.userId = :userId and o.purpose = :purpose and o.consumedAt is null and o.deletedAt is null")
    int consumeOlderForUser(@Param("userId") UUID userId, @Param("purpose") String purpose, @Param("now") Instant now);
}
