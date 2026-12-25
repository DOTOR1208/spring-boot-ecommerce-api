package com.ecommerce.service.impl;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import com.ecommerce.model.AuthProjectionStateStatus;
import com.ecommerce.service.ProjectionAuthDecision;
import com.ecommerce.service.TokenBlacklistService;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class RedisTokenBlacklistService implements TokenBlacklistService {

    public static final String PROJECTION_STATE_KEY = "auth:projection:state";
    public static final String PROJECTION_EPOCH_KEY = "auth:projection:epoch";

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

    /**
     * Atomically fences a recovery start on Auth Redis.
     * Only accepts strictly higher incomingEpoch and ALWAYS transitions state to REBUILDING (never READY).
     * KEYS = [epochKey, stateKey], ARGV = [incomingEpoch]
     */
    private static final DefaultRedisScript<Long> START_RECOVERY_SCRIPT = new DefaultRedisScript<>(
            "local curEpoch = tonumber(redis.call('GET', KEYS[1]) or '0') "
                    + "local incEpoch = tonumber(ARGV[1]) "
                    + "if not incEpoch or incEpoch <= curEpoch then "
                    + "  return 0 "
                    + "end "
                    + "redis.call('SET', KEYS[1], ARGV[1]) "
                    + "redis.call('SET', KEYS[2], 'REBUILDING') "
                    + "return 1",
            Long.class
    );

    /**
     * Atomically publishes READY or DEGRADED on Auth Redis only if the current epoch matches expectedEpoch.
     * Rejects nil epoch or superseded epoch so stale coordinators cannot flip READY.
     * KEYS = [epochKey, stateKey], ARGV = [expectedEpoch, targetState]
     */
    private static final DefaultRedisScript<Long> PUBLISH_STATE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) ~= ARGV[1] then "
                    + "  return 0 "
                    + "end "
                    + "redis.call('SET', KEYS[2], ARGV[2]) "
                    + "return 1",
            Long.class
    );

    /**
     * Atomically transitions READY <-> DEGRADED for Reconciliation only when both epoch and state match.
     * Prevents Reconciliation from overwriting a newly started REBUILDING session at epoch + 1.
     * KEYS = [epochKey, stateKey], ARGV = [expectedEpoch, expectedState, targetState]
     */
    private static final DefaultRedisScript<Long> TRANSITION_STATE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) ~= ARGV[1] then "
                    + "  return 0 "
                    + "end "
                    + "if redis.call('GET', KEYS[2]) ~= ARGV[2] then "
                    + "  return 0 "
                    + "end "
                    + "redis.call('SET', KEYS[2], ARGV[3]) "
                    + "return 1",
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
        ProjectionAuthDecision decision = evaluateTokenStatus(familyId, userId, tokenVersion);
        return decision == ProjectionAuthDecision.REVOKED || decision == ProjectionAuthDecision.UNAVAILABLE_503;
    }

    @Override
    public ProjectionAuthDecision evaluateTokenStatus(
            final String familyId,
            final Integer userId,
            final long tokenVersion) {
        if (!StringUtils.hasText(familyId) || userId == null || userId <= 0) {
            return ProjectionAuthDecision.REVOKED;
        }

        List<String> keys = List.of(
                PROJECTION_STATE_KEY,
                PROJECTION_EPOCH_KEY,
                REVOKED_FAMILY_KEY_PREFIX + familyId,
                MIN_TOKEN_VERSION_KEY_PREFIX + userId
        );

        List<String> values = this.redisTemplate.opsForValue().multiGet(keys);
        if (values == null || values.size() != 4) {
            log.warn("Auth Redis MGET returned unexpected response; failing closed (503)");
            return ProjectionAuthDecision.UNAVAILABLE_503;
        }

        String state = values.get(0);
        String epochRaw = values.get(1);
        if (!isValidPositiveLong(epochRaw)) {
            log.warn("Auth Redis projection epoch is missing or invalid ('{}'); failing closed (503)", epochRaw);
            return ProjectionAuthDecision.UNAVAILABLE_503;
        }

        boolean isReady = AuthProjectionStateStatus.READY.name().equals(state);
        boolean isDegraded = AuthProjectionStateStatus.DEGRADED.name().equals(state);
        if (!isReady && !isDegraded) {
            log.warn("Auth Redis projection state is '{}' (epoch={}); failing closed (503)", state, epochRaw);
            return ProjectionAuthDecision.UNAVAILABLE_503;
        }

        if (values.get(2) != null) {
            log.warn("Rejected JWT token belonging to revoked family '{}'", familyId);
            return ProjectionAuthDecision.REVOKED;
        }

        if (StringUtils.hasText(values.get(3))) {
            long minTokenVersion = Long.parseLong(values.get(3));
            if (tokenVersion < minTokenVersion) {
                log.warn("Rejected JWT token for userId={} (tv={} < minTokenVersion={})",
                        userId, tokenVersion, minTokenVersion);
                return ProjectionAuthDecision.REVOKED;
            }
        }

        return isDegraded ? ProjectionAuthDecision.DEGRADED_CHECK_DB : ProjectionAuthDecision.ALLOWED;
    }

    @Override
    public boolean startProjectionRecovery(final long incomingEpoch) {
        if (incomingEpoch <= 0) {
            return false;
        }
        Long result = this.redisTemplate.execute(
                START_RECOVERY_SCRIPT,
                List.of(PROJECTION_EPOCH_KEY, PROJECTION_STATE_KEY),
                String.valueOf(incomingEpoch)
        );
        return Long.valueOf(1L).equals(result);
    }

    @Override
    public boolean publishProjectionState(final long expectedEpoch, final AuthProjectionStateStatus targetState) {
        if (expectedEpoch <= 0 || targetState == null) {
            return false;
        }
        Long result = this.redisTemplate.execute(
                PUBLISH_STATE_SCRIPT,
                List.of(PROJECTION_EPOCH_KEY, PROJECTION_STATE_KEY),
                String.valueOf(expectedEpoch),
                targetState.name()
        );
        return Long.valueOf(1L).equals(result);
    }

    @Override
    public boolean transitionProjectionState(
            final long expectedEpoch,
            final AuthProjectionStateStatus expectedState,
            final AuthProjectionStateStatus targetState) {
        if (expectedEpoch <= 0 || expectedState == null || targetState == null) {
            return false;
        }
        Long result = this.redisTemplate.execute(
                TRANSITION_STATE_SCRIPT,
                List.of(PROJECTION_EPOCH_KEY, PROJECTION_STATE_KEY),
                String.valueOf(expectedEpoch),
                expectedState.name(),
                targetState.name()
        );
        return Long.valueOf(1L).equals(result);
    }

    @Override
    public Optional<String> getProjectionState() {
        return Optional.ofNullable(this.redisTemplate.opsForValue().get(PROJECTION_STATE_KEY));
    }

    @Override
    public Optional<Long> getProjectionEpoch() {
        String raw = this.redisTemplate.opsForValue().get(PROJECTION_EPOCH_KEY);
        if (!isValidPositiveLong(raw)) {
            return Optional.empty();
        }
        return Optional.of(Long.parseLong(raw));
    }

    @Override
    public List<Boolean> checkFamiliesPresent(final List<String> familyIds) {
        if (familyIds == null || familyIds.isEmpty()) {
            return List.of();
        }
        List<String> keys = new ArrayList<>(familyIds.size());
        for (String fid : familyIds) {
            keys.add(REVOKED_FAMILY_KEY_PREFIX + fid);
        }
        List<String> values = this.redisTemplate.opsForValue().multiGet(keys);
        List<Boolean> present = new ArrayList<>(familyIds.size());
        for (int i = 0; i < familyIds.size(); i++) {
            present.add(values != null && i < values.size() && values.get(i) != null);
        }
        return present;
    }

    @Override
    public List<Long> getMinTokenVersions(final List<Integer> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return List.of();
        }
        List<String> keys = new ArrayList<>(userIds.size());
        for (Integer uid : userIds) {
            keys.add(MIN_TOKEN_VERSION_KEY_PREFIX + uid);
        }
        List<String> values = this.redisTemplate.opsForValue().multiGet(keys);
        List<Long> versions = new ArrayList<>(userIds.size());
        for (int i = 0; i < userIds.size(); i++) {
            String raw = (values != null && i < values.size()) ? values.get(i) : null;
            if (StringUtils.hasText(raw)) {
                try {
                    versions.add(Long.parseLong(raw));
                } catch (NumberFormatException ex) {
                    versions.add(null);
                }
            } else {
                versions.add(null);
            }
        }
        return versions;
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

    private boolean isValidPositiveLong(final String raw) {
        if (!StringUtils.hasText(raw)) {
            return false;
        }
        try {
            return Long.parseLong(raw) > 0L;
        } catch (NumberFormatException ex) {
            return false;
        }
    }
}
