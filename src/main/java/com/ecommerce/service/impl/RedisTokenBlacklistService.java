package com.ecommerce.service.impl;

import java.util.Collections;
import java.util.List;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import com.ecommerce.service.TokenBlacklistService;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class RedisTokenBlacklistService implements TokenBlacklistService {

    private static final String MIN_TOKEN_VERSION_KEY_PREFIX = "auth:min-token-version:";
    private static final String REVOKED_FAMILY_KEY_PREFIX = "auth:revoked-family:";

    /**
     * Monotonic SET_MAX_WITH_TTL script for user-level minTokenVersion.
     * Note: Lua 5.1 represents numbers as IEEE-754 doubles (exact integer precision up to 2^53),
     * far above practical User.tokenVersion values.
     * Handles absent keys (default -1) and repairs persistent keys (PTTL == -1) while never shortening TTL.
     */
    private static final DefaultRedisScript<Long> SET_MAX_WITH_TTL_SCRIPT = new DefaultRedisScript<>(
            "local current = tonumber(redis.call('GET', KEYS[1]) or '-1') "
                    + "local incoming = tonumber(ARGV[1]) "
                    + "local ttlMs = tonumber(ARGV[2]) "
                    + "if incoming > current then "
                    + "  local currentTtl = redis.call('PTTL', KEYS[1]) "
                    + "  local effectiveTtl = ttlMs "
                    + "  if currentTtl > effectiveTtl then effectiveTtl = currentTtl end "
                    + "  redis.call('SET', KEYS[1], tostring(incoming), 'PX', effectiveTtl) "
                    + "  return 1 "
                    + "else "
                    + "  local currentTtl = redis.call('PTTL', KEYS[1]) "
                    + "  if currentTtl == -1 or (currentTtl >= 0 and currentTtl < ttlMs) then "
                    + "    redis.call('PEXPIRE', KEYS[1], ttlMs) "
                    + "  end "
                    + "  return 0 "
                    + "end",
            Long.class
    );

    /**
     * Monotonic TTL script for terminal family revocation markers.
     * Never shortens an existing marker's TTL and repairs persistent keys (PTTL == -1).
     */
    private static final DefaultRedisScript<Long> SET_FAMILY_REVOKED_SCRIPT = new DefaultRedisScript<>(
            "local ttlMs = tonumber(ARGV[1]) "
                    + "local currentTtl = redis.call('PTTL', KEYS[1]) "
                    + "if currentTtl == -2 then "
                    + "  redis.call('SET', KEYS[1], '1', 'PX', ttlMs) "
                    + "  return 1 "
                    + "elseif currentTtl == -1 or currentTtl < ttlMs then "
                    + "  redis.call('PEXPIRE', KEYS[1], ttlMs) "
                    + "  return 1 "
                    + "end "
                    + "return 0",
            Long.class
    );

    private final StringRedisTemplate redisTemplate;

    public RedisTokenBlacklistService(
            @Qualifier("authStringRedisTemplate") final StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Value("${jwt.duration:900}")
    private long jwtDurationSeconds = 900L;

    @Value("${jwt.max-outstanding-duration:${jwt.duration:900}}")
    private long maxOutstandingJwtDurationSeconds = 900L;

    @Value("${jwt.revocation-ttl-buffer-seconds:60}")
    private long revocationTtlBufferSeconds = 60L;

    @Override
    public void updateMinTokenVersion(final Integer userId, final long minVersion) {
        updateMinTokenVersion(userId, minVersion, getEffectiveRevocationWindowMillis());
    }

    @Override
    public void updateMinTokenVersion(final Integer userId, final long minVersion, final long ttlMillis) {
        if (userId == null || userId <= 0 || minVersion < 0 || ttlMillis <= 0) {
            return;
        }
        String key = MIN_TOKEN_VERSION_KEY_PREFIX + userId;
        this.redisTemplate.execute(
                SET_MAX_WITH_TTL_SCRIPT,
                Collections.singletonList(key),
                String.valueOf(minVersion),
                String.valueOf(ttlMillis)
        );
        log.info("Synced minTokenVersion={} for userId={} on Auth Redis (ttl={} ms)", minVersion, userId, ttlMillis);
    }

    @Override
    public boolean isTokenVersionRevoked(final Integer userId, final long tokenVersion) {
        if (userId == null || userId <= 0) {
            return false;
        }
        String key = MIN_TOKEN_VERSION_KEY_PREFIX + userId;
        String value = this.redisTemplate.opsForValue().get(key);
        if (!StringUtils.hasText(value)) {
            return false;
        }
        long minTokenVersion = Long.parseLong(value);
        return tokenVersion < minTokenVersion;
    }

    @Override
    public void revokeFamily(final String familyId) {
        revokeFamily(familyId, getEffectiveRevocationWindowMillis());
    }

    @Override
    public void revokeFamily(final String familyId, final long ttlMillis) {
        if (!StringUtils.hasText(familyId) || ttlMillis <= 0) {
            return;
        }
        String key = REVOKED_FAMILY_KEY_PREFIX + familyId;
        this.redisTemplate.execute(
                SET_FAMILY_REVOKED_SCRIPT,
                Collections.singletonList(key),
                String.valueOf(ttlMillis)
        );
        log.warn("Revoked token family '{}' on Auth Redis (ttl={} ms)", familyId, ttlMillis);
    }

    @Override
    public boolean isFamilyRevoked(final String familyId) {
        if (!StringUtils.hasText(familyId)) {
            return false;
        }
        String key = REVOKED_FAMILY_KEY_PREFIX + familyId;
        return Boolean.TRUE.equals(this.redisTemplate.hasKey(key));
    }

    @Override
    public boolean isTokenRevoked(final String familyId, final Integer userId, final long tokenVersion) {
        if (!StringUtils.hasText(familyId) || userId == null || userId <= 0) {
            return true;
        }

        List<String> keys = List.of(
                REVOKED_FAMILY_KEY_PREFIX + familyId,
                MIN_TOKEN_VERSION_KEY_PREFIX + userId
        );

        List<String> values = this.redisTemplate.opsForValue().multiGet(keys);
        if (values == null || values.size() != 2) {
            return false;
        }

        if (values.get(0) != null) {
            log.warn("Rejected JWT token belonging to revoked family '{}'", familyId);
            return true;
        }
        if (StringUtils.hasText(values.get(1))) {
            long minTokenVersion = Long.parseLong(values.get(1));
            if (tokenVersion < minTokenVersion) {
                log.warn("Rejected JWT token for userId={} (tv={} < minTokenVersion={})",
                        userId, tokenVersion, minTokenVersion);
                return true;
            }
        }
        return false;
    }

    @Override
    public long getEffectiveRevocationWindowMillis() {
        long maxLifetimeSeconds = Math.max(this.jwtDurationSeconds, this.maxOutstandingJwtDurationSeconds);
        if (maxLifetimeSeconds <= 0) {
            return 0L;
        }
        long bufferSeconds = Math.max(0L, this.revocationTtlBufferSeconds);
        return (maxLifetimeSeconds + bufferSeconds) * 1000L;
    }
}
