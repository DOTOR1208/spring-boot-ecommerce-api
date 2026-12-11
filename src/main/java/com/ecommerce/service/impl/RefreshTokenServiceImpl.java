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
import com.ecommerce.model.User;
import com.ecommerce.repository.RefreshTokenRepository;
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
    private final TokenBlacklistService tokenBlacklistService;

    @Value("${jwt.refresh-duration:604800}")
    private long refreshDurationSeconds;

    @Override
    @Transactional
    public IssuedRefreshToken createRefreshToken(final User user) {
        return createRefreshToken(user, UUID.randomUUID().toString());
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

        String tokenHash = sha256Hex(rawToken);
        RefreshToken refreshToken = this.refreshTokenRepository.findByTokenHash(tokenHash)
                .orElseThrow(() -> new BadRequestException("Invalid refresh token"));

        if (refreshToken.isRevoked()) {
            String familyId = refreshToken.getFamilyId();
            log.warn("SECURITY ALERT: Refresh token reuse detected for user '{}' in family '{}'. Revoking entire token family.",
                    refreshToken.getUser().getUserName(), familyId);
            this.refreshTokenRepository.revokeAllByFamilyId(familyId);
            this.tokenBlacklistService.revokeFamily(familyId);
            throw new BadRequestException("Refresh token reuse detected. Session revoked.");
        }

        if (refreshToken.getExpiryDate().isBefore(Instant.now())) {
            log.warn("Rejected expired refresh token for user '{}'", refreshToken.getUser().getUserName());
            throw new BadRequestException("Refresh token has expired");
        }

        refreshToken.setRevoked(true);
        this.refreshTokenRepository.save(refreshToken);

        return new RotatedSession(refreshToken.getUser(), refreshToken.getFamilyId());
    }

    @Override
    @Transactional
    public void revokeSessionByRefreshToken(final String rawRefreshToken) {
        if (!StringUtils.hasText(rawRefreshToken)) {
            return;
        }
        String tokenHash = sha256Hex(rawRefreshToken);
        this.refreshTokenRepository.findByTokenHash(tokenHash).ifPresent(token -> {
            if (token.isRevoked() || token.getExpiryDate().isBefore(Instant.now())) {
                log.debug("Refresh token in family '{}' is already revoked or expired; skipping", token.getFamilyId());
                return;
            }
            revokeFamilyById(token.getFamilyId());
        });
    }

    @Override
    @Transactional
    public void revokeFamilyById(final String familyId) {
        if (!StringUtils.hasText(familyId)) {
            return;
        }
        int revokedCount = this.refreshTokenRepository.revokeAllByFamilyId(familyId);
        this.tokenBlacklistService.revokeFamily(familyId);
        log.info("Revoked {} refresh token(s) and active access tokens for family '{}'", revokedCount, familyId);
    }

    @Override
    @Transactional
    public void revokeAllUserRefreshTokens(final User user) {
        int revokedCount = this.refreshTokenRepository.revokeAllActiveByUser(user);
        log.info("Revoked {} active refresh token(s) for user '{}'", revokedCount, user.getUserName());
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
