package com.ecommerce.service.impl;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import com.ecommerce.service.TokenBlacklistService;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class RedisTokenBlacklistService implements TokenBlacklistService {

    private static final String BLACKLIST_KEY_PREFIX = "auth:blacklist:";
    private static final String REVOKED_BEFORE_KEY_PREFIX = "auth:revoked-before:";
    private static final String REVOKED_FAMILY_KEY_PREFIX = "auth:revoked-family:";

    private final StringRedisTemplate redisTemplate;

    public RedisTokenBlacklistService(
            @Qualifier("authStringRedisTemplate") final StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Value("${jwt.duration:900}")
    private long jwtDurationSeconds;

    @Override
    public void blacklistToken(final String jti, final long ttlMillis) {
        if (!StringUtils.hasText(jti) || ttlMillis <= 0) {
            log.debug("Skipping blacklist for empty JTI or expired token (ttlMillis={})", ttlMillis);
            return;
        }
        String key = BLACKLIST_KEY_PREFIX + jti;
        this.redisTemplate.opsForValue().set(key, "1", Duration.ofMillis(ttlMillis));
        log.info("Blacklisted JWT token with JTI '{}' for {} ms", jti, ttlMillis);
    }

    @Override
    public boolean isTokenBlacklisted(final String jti) {
        if (!StringUtils.hasText(jti)) {
            return false;
        }
        String key = BLACKLIST_KEY_PREFIX + jti;
        return Boolean.TRUE.equals(this.redisTemplate.hasKey(key));
    }

    @Override
    public void revokeAllUserAccessTokens(final String username) {
        if (!StringUtils.hasText(username) || this.jwtDurationSeconds <= 0) {
            return;
        }
        String key = REVOKED_BEFORE_KEY_PREFIX + username;
        String revokedAtMillis = String.valueOf(System.currentTimeMillis());
        this.redisTemplate.opsForValue().set(key, revokedAtMillis, Duration.ofSeconds(this.jwtDurationSeconds));
        log.info("Revoked all active access tokens for user '{}' issued before {}", username, revokedAtMillis);
    }

    @Override
    public boolean isIssuedBeforeRevocation(final String username, final long issuedAtMillis) {
        if (!StringUtils.hasText(username)) {
            return false;
        }
        String key = REVOKED_BEFORE_KEY_PREFIX + username;
        String value = this.redisTemplate.opsForValue().get(key);
        if (!StringUtils.hasText(value)) {
            return false;
        }
        long revokedBeforeMillis = Long.parseLong(value);
        return issuedAtMillis < revokedBeforeMillis;
    }

    @Override
    public void revokeFamily(final String familyId) {
        if (!StringUtils.hasText(familyId) || this.jwtDurationSeconds <= 0) {
            return;
        }
        String key = REVOKED_FAMILY_KEY_PREFIX + familyId;
        this.redisTemplate.opsForValue().set(key, "1", Duration.ofSeconds(this.jwtDurationSeconds));
        log.warn("Revoked token family '{}' on Redis for {} s", familyId, this.jwtDurationSeconds);
    }

    @Override
    public boolean isFamilyRevoked(final String familyId) {
        if (!StringUtils.hasText(familyId)) {
            return false;
        }
        String key = REVOKED_FAMILY_KEY_PREFIX + familyId;
        return Boolean.TRUE.equals(this.redisTemplate.hasKey(key));
    }
}
