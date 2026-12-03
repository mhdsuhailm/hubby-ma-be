
package com.hubby.backend.repository;

import com.hubby.backend.entity.UserSession;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import jakarta.persistence.LockModeType;

import java.util.Optional;
import java.util.UUID;

public interface UserSessionRepository
        extends JpaRepository<UserSession, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from UserSession s where s.refreshTokenHash = :hash and s.deletedAt is null")
    Optional<UserSession> findByHashForUpdate(@Param("hash") String refreshTokenHash);

    @Query("select s from UserSession s where s.userId = :userId and s.revokedAt is null and s.deletedAt is null")
    java.util.List<UserSession> findActiveByUserId(@Param("userId") UUID userId);
}
