
package com.hubby.backend.entity;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "otp_verifications")
public class OtpVerification {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "pending_registration_id")
    private UUID pendingRegistrationId;

    @Column(name = "user_id")
    private UUID userId;

    @Column(name = "destination", nullable = false, length = 320)
    private String destination;

    @Column(name = "destination_type", nullable = false)
    private String destinationType = "email";

    @Column(name = "purpose", nullable = false)
    private String purpose;

    @Column(name = "otp_hash", nullable = false)
    private String otpHash;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "attempts", nullable = false)
    private short attempts = 0;

    @Column(name = "consumed_at")
    private Instant consumedAt;

    @Column(name = "verified_at")
    private Instant verifiedAt;

    @Column(name = "reset_ticket_hash", length = 64)
    private String resetTicketHash;

    @Column(name = "created_at", insertable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "deleted_at")
    private Instant deletedAt;

    public OtpVerification() {
    }

    public UUID getId() {
        return id;
    }

    public UUID getPendingRegistrationId() {
        return pendingRegistrationId;
    }

    public void setPendingRegistrationId(UUID pendingRegistrationId) {
        this.pendingRegistrationId = pendingRegistrationId;
    }

    public UUID getUserId() {
        return userId;
    }

    public void setUserId(UUID userId) {
        this.userId = userId;
    }

    public String getDestination() {
        return destination;
    }

    public void setDestination(String destination) {
        this.destination = destination;
    }

    public String getDestinationType() {
        return destinationType;
    }

    public String getPurpose() {
        return purpose;
    }

    public void setPurpose(String purpose) {
        this.purpose = purpose;
    }

    public String getOtpHash() {
        return otpHash;
    }

    public void setOtpHash(String otpHash) {
        this.otpHash = otpHash;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(Instant expiresAt) {
        this.expiresAt = expiresAt;
    }

    public short getAttempts() {
        return attempts;
    }

    public void setAttempts(short attempts) {
        this.attempts = attempts;
    }

    public Instant getConsumedAt() {
        return consumedAt;
    }

    public void setConsumedAt(Instant consumedAt) {
        this.consumedAt = consumedAt;
    }

    public Instant getVerifiedAt() { return verifiedAt; }
    public void setVerifiedAt(Instant verifiedAt) { this.verifiedAt = verifiedAt; }
    public String getResetTicketHash() { return resetTicketHash; }
    public void setResetTicketHash(String resetTicketHash) { this.resetTicketHash = resetTicketHash; }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getDeletedAt() {
        return deletedAt;
    }

    public void setDeletedAt(Instant deletedAt) {
        this.deletedAt = deletedAt;
    }
}
