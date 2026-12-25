package com.ecommerce.service.impl;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.hibernate.Hibernate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import com.ecommerce.exception.BadRequestException;
import com.ecommerce.model.RefreshToken;
import com.ecommerce.model.TokenFamily;
import com.ecommerce.model.User;
import com.ecommerce.repository.AuthProjectionStateRepository;
import com.ecommerce.repository.RefreshTokenRepository;
import com.ecommerce.repository.RefreshTokenRepository.TokenLookupProjection;
import com.ecommerce.repository.TokenFamilyRepository;
import com.ecommerce.repository.UserRepository;
import com.ecommerce.service.AuthRevocationOutboxService;
import com.ecommerce.service.RefreshTokenService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class RefreshTokenServiceImpl implements RefreshTokenService {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final int TOKEN_BYTE_LENGTH = 32;

    private final AuthProjectionStateRepository authProjectionStateRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final TokenFamilyRepository tokenFamilyRepository;
    private final UserRepository userRepository;
    private final AuthRevocationOutboxService authRevocationOutboxService;

    @Value("${jwt.refresh-duration:604800}")
    private long refreshDurationSeconds;

    @Override
    @Transactional
    public IssuedRefreshToken createInitialSession(final String username, final String authenticatedPasswordHash) {
        User lockedUser = this.userRepository.findByUserNameForShare(username)
                .orElseThrow(() -> new BadCredentialsException("Invalid username or password"));

        if (lockedUser.isDeleted()) {
            log.warn("Rejected sign-in session creation for deleted user '{}'", username);
            throw new DisabledException("User account is disabled");
        }

        if (!Objects.equals(lockedUser.getPassword(), authenticatedPasswordHash)) {
            log.warn("Rejected sign-in session creation for user '{}': password changed concurrently", username);
            throw new BadCredentialsException("Invalid username or password");
        }

        return createRefreshToken(lockedUser);
    }

    @Override
    @Transactional
    public IssuedRefreshToken createRefreshToken(final User user) {
        String familyId = UUID.randomUUID().toString();
        this.tokenFamilyRepository.save(TokenFamily.builder()
                .familyId(familyId)
                .user(user)
                .revoked(false)
                .createdAt(Instant.now())
                .build());
        return createRefreshToken(user, familyId);
    }

    @Override
    @Transactional
    public IssuedRefreshToken createRefreshToken(final User user, final String familyId) {
        String rawToken = generateOpaqueToken();
        Instant now = Instant.now();
        Instant expiry = now.plusSeconds(this.refreshDurationSeconds);

        RefreshToken entity = RefreshToken.builder()
                .tokenHash(sha256Hex(rawToken))
                .familyId(familyId)
                .user(user)
                .expiryDate(expiry)
                .revoked(false)
                .createdAt(now)
                .build();

        this.refreshTokenRepository.save(entity);
        log.debug("Created refresh token for user '{}' in family '{}'", user.getUserName(), familyId);

        return new IssuedRefreshToken(rawToken, Date.from(expiry), familyId, user.getTokenVersion());
    }

    @Override
    @Transactional(noRollbackFor = BadRequestException.class)
    public RotatedSession verifyAndRotate(final String rawToken) {
        if (!StringUtils.hasText(rawToken)) {
            throw new BadRequestException("Refresh token must not be blank");
        }

        Instant now = Instant.now();
        String tokenHash = sha256Hex(rawToken);
        TokenLookupProjection meta = this.refreshTokenRepository.findMetadataByTokenHash(tokenHash)
                .orElseThrow(() -> new BadRequestException("Invalid refresh token"));

        // Lock ordering contract: ProjectionState (S) -> User (S) -> TokenFamily (X) -> RefreshToken
        // Acquired before User (S) so reuse-detection revocation never reverses lock order.
        this.authProjectionStateRepository.findSingletonForShare();

        User lockedUser = this.userRepository.findByIdForShare(meta.userId())
                .orElseThrow(() -> new BadRequestException("Invalid refresh token"));
        Hibernate.initialize(lockedUser.getRoles());

        String familyId = meta.familyId();
        TokenFamily family = this.tokenFamilyRepository.findByFamilyIdForUpdate(familyId).orElse(null);

        if (lockedUser.isDeleted()) {
            log.warn("Rejected refresh attempt for soft-deleted user '{}'", lockedUser.getUserName());
            throw new BadRequestException("User account is disabled");
        }

        if (family == null || family.isRevoked()) {
            log.debug("Rejected refresh attempt on missing or already-revoked family '{}' for user '{}'",
                    familyId, lockedUser.getUserName());
            throw new BadRequestException("Refresh token reuse detected. Session revoked.");
        }

        int consumed = this.refreshTokenRepository.consumeActiveToken(tokenHash, now);
        if (consumed == 1) {
            return new RotatedSession(lockedUser, familyId);
        }

        RefreshToken latestToken = this.refreshTokenRepository.findByTokenHashForShare(tokenHash)
                .orElseThrow(() -> new BadRequestException("Invalid refresh token"));

        if (latestToken.isRevoked() || latestToken.getExpiryDate().isAfter(now)) {
            if (revokeFamilyInternal(familyId)) {
                log.warn("SECURITY ALERT: Refresh token reuse detected for user '{}' in family '{}'. Revoked entire token family.",
                        lockedUser.getUserName(), familyId);
            } else {
                log.debug("Rejected duplicate refresh attempt on already-revoked family '{}' for user '{}'",
                        familyId, lockedUser.getUserName());
            }
            throw new BadRequestException("Refresh token reuse detected. Session revoked.");
        }

        log.warn("Rejected expired refresh token for user '{}'", lockedUser.getUserName());
        throw new BadRequestException("Refresh token has expired");
    }

    @Override
    @Transactional
    public void revokeSessionByRefreshToken(final String rawRefreshToken) {
        if (!StringUtils.hasText(rawRefreshToken)) {
            return;
        }
        String tokenHash = sha256Hex(rawRefreshToken);
        TokenLookupProjection meta = this.refreshTokenRepository.findMetadataByTokenHash(tokenHash).orElse(null);
        if (meta == null || meta.expiryDate().isBefore(Instant.now())) {
            log.debug("Logout ignored: refresh token is invalid or expired");
            return;
        }

        // Lock ordering contract: ProjectionState (S) -> TokenFamily (X) -> RefreshToken
        this.authProjectionStateRepository.findSingletonForShare();

        String familyId = meta.familyId();
        TokenFamily family = this.tokenFamilyRepository.findByFamilyIdForUpdate(familyId).orElse(null);
        if (family != null && family.isRevoked()) {
            log.debug("Logout ignored: session family '{}' is already revoked", familyId);
            return;
        }

        Instant revokedAt = Instant.now();
        if (family != null) {
            family.markRevoked(revokedAt);
            this.tokenFamilyRepository.save(family);
        }
        int revokedCount = this.refreshTokenRepository.revokeAllByFamilyId(familyId);
        if (family != null || revokedCount > 0) {
            this.authRevocationOutboxService.enqueueFamilyRevocation(familyId, revokedAt);
            log.info("Revoked session family '{}' ({} active refresh token(s)) and enqueued Auth revocation outbox event",
                    familyId, revokedCount);
        }
    }

    @Override
    @Transactional
    public void revokeFamilyById(final String familyId) {
        if (!StringUtils.hasText(familyId)) {
            return;
        }
        // Lock ordering contract: ProjectionState (S) -> TokenFamily (X) -> RefreshToken
        this.authProjectionStateRepository.findSingletonForShare();
        revokeFamilyInternal(familyId);
    }

    private boolean revokeFamilyInternal(final String familyId) {
        if (!StringUtils.hasText(familyId)) {
            return false;
        }
        TokenFamily family = this.tokenFamilyRepository.findByFamilyIdForUpdate(familyId).orElse(null);
        if (family != null && family.isRevoked()) {
            log.debug("Family '{}' is already revoked; skipping duplicate revocation and audit log", familyId);
            return false;
        }
        Instant revokedAt = Instant.now();
        boolean familyNewlyRevoked = false;
        if (family != null) {
            family.markRevoked(revokedAt);
            this.tokenFamilyRepository.save(family);
            familyNewlyRevoked = true;
        }
        int revokedCount = this.refreshTokenRepository.revokeAllByFamilyId(familyId);
        if (familyNewlyRevoked || revokedCount > 0) {
            this.authRevocationOutboxService.enqueueFamilyRevocation(familyId, revokedAt);
            log.info("Revoked {} refresh token(s) and enqueued Auth revocation outbox event for family '{}'",
                    revokedCount, familyId);
            return true;
        }
        log.debug("No active family or refresh tokens found for family '{}'; skipping duplicate revocation and audit log", familyId);
        return false;
    }

    @Override
    @Transactional
    public void revokeAllUserRefreshTokens(final User user) {
        List<TokenFamily> activeFamilies = this.tokenFamilyRepository.findAllActiveByUserForUpdate(user);
        if (!activeFamilies.isEmpty()) {
            Instant revokedAt = user.getTokenVersionUpdatedAt() != null
                    ? user.getTokenVersionUpdatedAt()
                    : Instant.now();
            for (TokenFamily family : activeFamilies) {
                family.markRevoked(revokedAt);
            }
            this.tokenFamilyRepository.saveAllAndFlush(activeFamilies);
        }
        int revokedCount = this.refreshTokenRepository.revokeAllActiveByUser(user);
        log.info("Revoked {} session family/families and {} active refresh token(s) for user '{}'",
                activeFamilies.size(), revokedCount, user.getUserName());
    }

    private String generateOpaqueToken() {
        byte[] bytes = new byte[TOKEN_BYTE_LENGTH];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private String sha256Hex(final String rawToken) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashBytes = digest.digest(rawToken.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashBytes);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm not available", ex);
        }
    }
}
