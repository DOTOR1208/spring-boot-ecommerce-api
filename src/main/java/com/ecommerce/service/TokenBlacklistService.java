package com.ecommerce.service;

public interface TokenBlacklistService {

    void blacklistToken(String jti, long ttlMillis);

    boolean isTokenBlacklisted(String jti);

    void revokeAllUserAccessTokens(String username);

    boolean isIssuedBeforeRevocation(String username, long issuedAtMillis);

    void revokeFamily(String familyId);

    boolean isFamilyRevoked(String familyId);
}
