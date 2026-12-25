package com.ecommerce.controller;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.ecommerce.envelope.ErrorCode;
import com.ecommerce.envelope.ErrorResponse;
import com.ecommerce.envelope.SuccessResponse;
import com.ecommerce.model.AuthProjectionStateStatus;
import com.ecommerce.service.AuthProjectionRecoveryService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@RestController
@RequestMapping("/api/admin/auth/outbox")
@RequiredArgsConstructor
public class AdminAuthOutboxController {

    private final AuthProjectionRecoveryService recoveryService;
    private final AtomicLong lastTriggeredAtMillis = new AtomicLong(0L);

    @Value("${app.auth.projection.admin-reconcile-cooldown-ms:10000}")
    private long cooldownMillis = 10_000L;

    @PostMapping("/reconcile")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<?> reconcileOutbox(final Authentication authentication) {
        long now = System.currentTimeMillis();
        long previous = this.lastTriggeredAtMillis.get();
        if (previous > 0L && (now - previous) < this.cooldownMillis) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(ErrorResponse.of(
                            ErrorCode.TOO_MANY_REQUESTS,
                            "auth",
                            "Admin reconciliation cooldown active. Please retry shortly."
                    ));
        }
        if (!this.lastTriggeredAtMillis.compareAndSet(previous, now)) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(ErrorResponse.of(
                            ErrorCode.TOO_MANY_REQUESTS,
                            "auth",
                            "Admin reconciliation already in progress. Please retry shortly."
                    ));
        }

        String actor = authentication != null ? authentication.getName() : "unknown";
        log.info("AUDIT: Admin '{}' triggered Auth outbox/projection reconciliation", actor);
        AuthProjectionStateStatus resultingState = this.recoveryService.reconcileDeadAndRecover();

        return ResponseEntity.ok(SuccessResponse.of(
                Map.of("projectionState", resultingState.name())
        ));
    }
}
