package com.ecommerce.service;

public interface TokenBlacklistService {

    void blacklistToken(String jti, long ttlMillis);

    boolean isTokenBlacklisted(String jti);

    void revokeAllUserTokens(String username);

    boolean isIssuedBeforeRevocation(String username, long issuedAtMillis);
}
