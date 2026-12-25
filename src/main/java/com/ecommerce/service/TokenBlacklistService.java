package com.ecommerce.service;

import java.util.Optional;

import com.ecommerce.model.AuthProjectionStateStatus;

public interface TokenBlacklistService {

    void updateMinTokenVersion(Integer userId, long minVersion);

    void updateMinTokenVersion(Integer userId, long minVersion, long ttlMillis);

    boolean isTokenVersionRevoked(Integer userId, long tokenVersion);

    void revokeFamily(String familyId);

    void revokeFamily(String familyId, long ttlMillis);

    boolean isFamilyRevoked(String familyId);

    boolean isTokenRevoked(String familyId, Integer userId, long tokenVersion);

    ProjectionAuthDecision evaluateTokenStatus(String familyId, Integer userId, long tokenVersion);

    boolean startProjectionRecovery(long incomingEpoch);

    boolean publishProjectionState(long expectedEpoch, AuthProjectionStateStatus targetState);

    Optional<String> getProjectionState();

    Optional<Long> getProjectionEpoch();

    long getEffectiveRevocationWindowMillis();
}
