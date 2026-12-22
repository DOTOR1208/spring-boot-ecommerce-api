package com.ecommerce.service;

public interface TokenBlacklistService {

    void blacklistToken(String jti, long ttlMillis);

    boolean isTokenBlacklisted(String jti);

    void updateMinTokenVersion(String username, long minVersion);

    boolean isTokenVersionRevoked(String username, long tokenVersion);

    void revokeFamily(String familyId);

    boolean isFamilyRevoked(String familyId);

    boolean isTokenRevoked(String jti, String familyId, String username, long tokenVersion);
}
