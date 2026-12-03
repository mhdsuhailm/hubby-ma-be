package com.hubby.backend.repository;

import com.hubby.backend.entity.PendingRegistration;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface PendingRegistrationRepository
        extends JpaRepository<PendingRegistration, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from PendingRegistration p where p.id = :id")
    Optional<PendingRegistration> findByIdForUpdate(@Param("id") UUID id);

    /** The single open (not completed, not deleted) registration of a phone number, row-locked. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from PendingRegistration p where p.phoneE164 = :phone and p.completedAt is null and p.deletedAt is null")
    Optional<PendingRegistration> findActiveByPhoneForUpdate(@Param("phone") String phone);

    /**
     * Transaction-scoped advisory lock. pg_advisory_xact_lock() returns void, which Hibernate cannot map as a
     * native-query result, so the call is wrapped in a sub-select that returns a plain integer.
     */
    @Query(value = "select 1 from (select pg_advisory_xact_lock(hashtext(:identity))) as locked", nativeQuery = true)
    Integer lockIdentity(@Param("identity") String identity);

    /** Frees the phone number held by an expired, never-completed registration. */
    @Modifying
    @Query("update PendingRegistration p set p.deletedAt = :now where p.phoneE164 = :phone and p.expiresAt <= :now and p.completedAt is null and p.deletedAt is null")
    int releaseExpiredByPhone(@Param("phone") String phone, @Param("now") Instant now);
}
