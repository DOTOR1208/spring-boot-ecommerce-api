package com.ecommerce.service.impl;

import java.time.Duration;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import com.ecommerce.service.TokenBlacklistService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class RedisTokenBlacklistService implements TokenBlacklistService {

    private static final String BLACKLIST_KEY_PREFIX = "auth:blacklist:";

    private final StringRedisTemplate redisTemplate;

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
}
