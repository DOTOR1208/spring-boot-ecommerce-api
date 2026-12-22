package com.ecommerce.service.impl;

import java.time.Duration;
import java.util.ArrayList;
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

    private static final String BLACKLIST_KEY_PREFIX = "auth:blacklist:";
    private static final String MIN_TOKEN_VERSION_KEY_PREFIX = "auth:min-token-version:";
    private static final String REVOKED_FAMILY_KEY_PREFIX = "auth:revoked-family:";

    /**
     * Monotonic SET_MAX_WITH_TTL script.
     * Note: Lua 5.1 represents numbers as IEEE-754 doubles (exact integer precision up to 2^53),
     * which is far above the practical range of monotonic User.tokenVersion counters.
     * Handles absent keys (default -1) and persistent keys (PTTL == -1) so keys never become immortal.
     */
    private static final DefaultRedisScript<Long> SET_MAX_WITH_TTL_SCRIPT = new DefaultRedisScript<>(
            "local current = tonumber(redis.call('GET', KEYS[1]) or '-1') "
                    + "local incoming = tonumber(ARGV[1]) "
                    + "local ttlMs = tonumber(ARGV[2]) "
                    + "if incoming > current then "
                    + "  redis.call('SET', KEYS[1], tostring(incoming), 'PX', ttlMs) "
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

    private final StringRedisTemplate redisTemplate;

    public RedisTokenBlacklistService(
            @Qualifier("authStringRedisTemplate") final StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Value("${jwt.duration:900}")
    private long jwtDurationSeconds;

    @Value("${jwt.revocation-ttl-buffer-seconds:60}")
    private long revocationTtlBufferSeconds = 60L;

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
    public void updateMinTokenVersion(final String username, final long minVersion) {
        long ttlMillis = getRevocationTtlMillis();
        if (!StringUtils.hasText(username) || minVersion < 0 || ttlMillis <= 0) {
            return;
        }
        String key = MIN_TOKEN_VERSION_KEY_PREFIX + username;
        this.redisTemplate.execute(
                SET_MAX_WITH_TTL_SCRIPT,
                Collections.singletonList(key),
                String.valueOf(minVersion),
                String.valueOf(ttlMillis)
        );
        log.info("Synced minTokenVersion={} for user '{}' on Auth Redis (ttl={} ms)", minVersion, username, ttlMillis);
    }

    @Override
    public boolean isTokenVersionRevoked(final String username, final long tokenVersion) {
        if (!StringUtils.hasText(username)) {
            return false;
        }
        String key = MIN_TOKEN_VERSION_KEY_PREFIX + username;
        String value = this.redisTemplate.opsForValue().get(key);
        if (!StringUtils.hasText(value)) {
            return false;
        }
        long minTokenVersion = Long.parseLong(value);
        return tokenVersion < minTokenVersion;
    }

    @Override
    public void revokeFamily(final String familyId) {
        long ttlMillis = getRevocationTtlMillis();
        if (!StringUtils.hasText(familyId) || ttlMillis <= 0) {
            return;
        }
        String key = REVOKED_FAMILY_KEY_PREFIX + familyId;
        this.redisTemplate.opsForValue().set(key, "1", Duration.ofMillis(ttlMillis));
        log.warn("Revoked token family '{}' on Auth Redis for {} ms", familyId, ttlMillis);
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
    public boolean isTokenRevoked(final String jti, final String familyId,
                                  final String username, final long tokenVersion) {
        List<String> keys = new ArrayList<>(3);
        int jtiIdx = -1;
        int familyIdx = -1;
        int userIdx = -1;

        if (StringUtils.hasText(jti)) {
            jtiIdx = keys.size();
            keys.add(BLACKLIST_KEY_PREFIX + jti);
        }
        if (StringUtils.hasText(familyId)) {
            familyIdx = keys.size();
            keys.add(REVOKED_FAMILY_KEY_PREFIX + familyId);
        }
        if (StringUtils.hasText(username)) {
            userIdx = keys.size();
            keys.add(MIN_TOKEN_VERSION_KEY_PREFIX + username);
        }

        if (keys.isEmpty()) {
            return false;
        }

        List<String> values = this.redisTemplate.opsForValue().multiGet(keys);
        if (values == null || values.size() != keys.size()) {
            return false;
        }

        if (jtiIdx >= 0 && values.get(jtiIdx) != null) {
            log.warn("Rejected blacklisted JWT token with JTI '{}'", jti);
            return true;
        }
        if (familyIdx >= 0 && values.get(familyIdx) != null) {
            log.warn("Rejected JWT token belonging to revoked family '{}'", familyId);
            return true;
        }
        if (userIdx >= 0 && StringUtils.hasText(values.get(userIdx))) {
            long minTokenVersion = Long.parseLong(values.get(userIdx));
            if (tokenVersion < minTokenVersion) {
                log.warn("Rejected JWT token for user '{}' (tv={} < minTokenVersion={})",
                        username, tokenVersion, minTokenVersion);
                return true;
            }
        }
        return false;
    }

    private long getRevocationTtlMillis() {
        if (this.jwtDurationSeconds <= 0) {
            return 0L;
        }
        long bufferSeconds = Math.max(0L, this.revocationTtlBufferSeconds);
        return (this.jwtDurationSeconds + bufferSeconds) * 1000L;
    }
}
