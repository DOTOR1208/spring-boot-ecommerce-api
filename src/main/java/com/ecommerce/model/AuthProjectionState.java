package com.ecommerce.model;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "auth_projection_state")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AuthProjectionState {

    public static final Integer SINGLETON_ID = 1;

    @Id
    @Column(name = "id", nullable = false)
    private Integer id;

    @Enumerated(EnumType.STRING)
    @Column(name = "state", nullable = false, length = 24)
    private AuthProjectionStateStatus state;

    @Enumerated(EnumType.STRING)
    @Column(name = "pending_target_state", length = 24)
    private AuthProjectionStateStatus pendingTargetState;

    @Column(name = "epoch", nullable = false)
    private long epoch;

    @Column(name = "coordinator_id", length = 64)
    private String coordinatorId;

    @Column(name = "lease_until")
    private Instant leaseUntil;

    @Column(name = "last_rebuilt_at")
    private Instant lastRebuiltAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public static AuthProjectionState initialSingleton(final Instant now) {
        return AuthProjectionState.builder()
                .id(SINGLETON_ID)
                .state(AuthProjectionStateStatus.UNINITIALIZED)
                .pendingTargetState(null)
                .epoch(0L)
                .coordinatorId(null)
                .leaseUntil(null)
                .lastRebuiltAt(null)
                .updatedAt(now)
                .build();
    }
}
