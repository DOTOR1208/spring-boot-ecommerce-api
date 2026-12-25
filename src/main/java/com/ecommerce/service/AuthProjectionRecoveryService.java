package com.ecommerce.service;

import com.ecommerce.model.AuthProjectionStateStatus;

public interface AuthProjectionRecoveryService {

    /**
     * Triggers a single-flight asynchronous recovery on the current JVM if one is not already running.
     */
    void triggerRecoveryAsync();

    /**
     * Executes a synchronous projection recovery cycle (elect epoch -> fence Redis -> snapshot -> drain outbox
     * -> X-lock barrier CUTTING_OVER -> publish READY/DEGRADED -> finalize DB).
     *
     * @return resulting projection state after the attempt
     */
    AuthProjectionStateStatus runRecovery();

    /**
     * Requeues unexpired DEAD outbox events and executes a synchronous recovery cycle (Admin reconcile).
     *
     * @return resulting projection state after reconciliation
     */
    AuthProjectionStateStatus reconcileDeadAndRecover();

    /**
     * Ensures the singleton auth_projection_state row (id=1) exists in MySQL.
     */
    void ensureSingletonExists();
}
