package com.ecommerce.service;

public interface TokenBlacklistService {

    void blacklistToken(String jti, long ttlMillis);

    boolean isTokenBlacklisted(String jti);
}
