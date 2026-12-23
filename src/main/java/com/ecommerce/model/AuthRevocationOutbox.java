package com.ecommerce.model;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "auth_revocation_outbox", indexes = {
    @Index(name = "idx_outbox_poll", columnList = "status, next_retry_at, id"),
    @Index(name = "idx_outbox_lease", columnList = "status, lease_until"),
    @Index(name = "idx_outbox_status_type_expires", columnList = "status, event_type, expires_at"),
    @Index(name = "idx_outbox_cleanup", columnList = "status, processed_at")
})
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AuthRevocationOutbox {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(name = "event_type", nullable = false, length = 40)
    private AuthRevocationOutboxEventType eventType;

    @Column(name = "target_key", nullable = false, length = 128)
    private String targetKey;

    @Column(name = "target_version")
    private Long targetVersion;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private AuthRevocationOutboxStatus status;

    @Builder.Default
    @Column(name = "retry_count", nullable = false)
    private int retryCount = 0;

    @Column(name = "next_retry_at", nullable = false)
    private Instant nextRetryAt;

    @Column(name = "claim_token", length = 64)
    private String claimToken;

    @Column(name = "lease_until")
    private Instant leaseUntil;

    @Column(name = "last_error", length = 512)
    private String lastError;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "processed_at")
    private Instant processedAt;

    public void claim(final String newClaimToken, final Instant newLeaseUntil) {
        this.status = AuthRevocationOutboxStatus.PROCESSING;
        this.claimToken = newClaimToken;
        this.leaseUntil = newLeaseUntil;
    }
}
