package com.ecommerce.service.impl;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.HexFormat;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import com.ecommerce.exception.BadRequestException;
import com.ecommerce.model.RefreshToken;
import com.ecommerce.model.TokenFamily;
import com.ecommerce.model.User;
import com.ecommerce.repository.RefreshTokenRepository;
import com.ecommerce.repository.TokenFamilyRepository;
import com.ecommerce.service.RefreshTokenService;
import com.ecommerce.service.TokenBlacklistService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class RefreshTokenServiceImpl implements RefreshTokenService {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final int TOKEN_BYTE_LENGTH = 32;

    private final RefreshTokenRepository refreshTokenRepository;
    private final TokenFamilyRepository tokenFamilyRepository;
    private final TokenBlacklistService tokenBlacklistService;

    @Value("${jwt.refresh-duration:604800}")
    private long refreshDurationSeconds;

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

        return new IssuedRefreshToken(rawToken, Date.from(expiry), familyId);
    }

    @Override
    @Transactional(noRollbackFor = BadRequestException.class)
    public RotatedSession verifyAndRotate(final String rawToken) {
        if (!StringUtils.hasText(rawToken)) {
            throw new BadRequestException("Refresh token must not be blank");
        }

        Instant now = Instant.now();
        String tokenHash = sha256Hex(rawToken);
        RefreshToken refreshToken = this.refreshTokenRepository.findByTokenHashWithUser(tokenHash)
                .orElseThrow(() -> new BadRequestException("Invalid refresh token"));

        String familyId = refreshToken.getFamilyId();
        TokenFamily family = this.tokenFamilyRepository.findByFamilyIdForUpdate(familyId).orElse(null);
        if (family != null && family.isRevoked()) {
            log.debug("Rejected refresh attempt on already-revoked family '{}' for user '{}'",
                    familyId, refreshToken.getUser().getUserName());
            throw new BadRequestException("Refresh token reuse detected. Session revoked.");
        }

        int consumed = this.refreshTokenRepository.consumeActiveToken(tokenHash, now);
        if (consumed == 1) {
            return new RotatedSession(refreshToken.getUser(), familyId);
        }

        if (refreshToken.isRevoked() || refreshToken.getExpiryDate().isAfter(now)) {
            if (revokeFamilyInternal(familyId)) {
                log.warn("SECURITY ALERT: Refresh token reuse detected for user '{}' in family '{}'. Revoked entire token family.",
                        refreshToken.getUser().getUserName(), familyId);
            } else {
                log.debug("Rejected duplicate refresh attempt on already-revoked family '{}' for user '{}'",
                        familyId, refreshToken.getUser().getUserName());
            }
            throw new BadRequestException("Refresh token reuse detected. Session revoked.");
        }

        log.warn("Rejected expired refresh token for user '{}'", refreshToken.getUser().getUserName());
        throw new BadRequestException("Refresh token has expired");
    }

    @Override
    @Transactional
    public void revokeSessionByRefreshToken(final String rawRefreshToken) {
        if (!StringUtils.hasText(rawRefreshToken)) {
            return;
        }
        String tokenHash = sha256Hex(rawRefreshToken);
        RefreshToken token = this.refreshTokenRepository.findByTokenHash(tokenHash).orElse(null);
        if (token == null || token.getExpiryDate().isBefore(Instant.now())) {
            log.debug("Logout ignored: refresh token is invalid or expired");
            return;
        }

        String familyId = token.getFamilyId();
        TokenFamily family = this.tokenFamilyRepository.findByFamilyIdForUpdate(familyId).orElse(null);
        if (family != null && family.isRevoked()) {
            log.debug("Logout ignored: session family '{}' is already revoked", familyId);
            return;
        }

        if (family != null) {
            family.setRevoked(true);
            this.tokenFamilyRepository.save(family);
        }
        int revokedCount = this.refreshTokenRepository.revokeAllByFamilyId(familyId);
        if (family != null || revokedCount > 0) {
            this.tokenBlacklistService.revokeFamily(familyId);
            log.info("Revoked session family '{}' ({} active refresh token(s)) and active access tokens", familyId, revokedCount);
        }
    }

    @Override
    @Transactional
    public void revokeFamilyById(final String familyId) {
        revokeFamilyInternal(familyId);
    }

    private boolean revokeFamilyInternal(final String familyId) {
        if (!StringUtils.hasText(familyId)) {
            return false;
        }
        this.tokenFamilyRepository.findByFamilyIdForUpdate(familyId).ifPresent(family -> {
            if (!family.isRevoked()) {
                family.setRevoked(true);
                this.tokenFamilyRepository.save(family);
            }
        });
        int revokedCount = this.refreshTokenRepository.revokeAllByFamilyId(familyId);
        if (revokedCount > 0) {
            this.tokenBlacklistService.revokeFamily(familyId);
            log.info("Revoked {} refresh token(s) and active access tokens for family '{}'", revokedCount, familyId);
            return true;
        }
        log.debug("No active refresh tokens found for family '{}'; skipping duplicate revocation and audit log", familyId);
        return false;
    }

    @Override
    @Transactional
    public void revokeAllUserRefreshTokens(final User user) {
        int revokedFamilies = this.tokenFamilyRepository.revokeAllActiveByUser(user);
        int revokedCount = this.refreshTokenRepository.revokeAllActiveByUser(user);
        log.info("Revoked {} session family/families and {} active refresh token(s) for user '{}'",
                revokedFamilies, revokedCount, user.getUserName());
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
