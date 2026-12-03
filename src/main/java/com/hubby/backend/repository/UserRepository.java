package com.hubby.backend.repository;

import com.hubby.backend.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface UserRepository extends JpaRepository<User, UUID> {

    /**
     * Phone numbers and e-mails stay reserved while an account is soft-deleted
     * (see users_phone_reserved_uq / users_email_reserved_uq), so registration checks must not filter on deleted_at.
     */
    boolean existsByPhoneE164(String phoneE164);

    boolean existsByEmail(String email);

    Optional<User> findByPhoneE164AndDeletedAtIsNull(String phoneE164);

    Optional<User> findByEmailAndDeletedAtIsNull(String email);

    Optional<User> findByFirebaseUidAndDeletedAtIsNull(String firebaseUid);
}
