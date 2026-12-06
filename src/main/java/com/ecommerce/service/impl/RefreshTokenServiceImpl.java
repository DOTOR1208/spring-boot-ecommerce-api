package com.ecommerce.service.impl;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.HexFormat;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import com.ecommerce.exception.BadRequestException;
import com.ecommerce.model.RefreshToken;
import com.ecommerce.model.User;
import com.ecommerce.repository.RefreshTokenRepository;
import com.ecommerce.service.RefreshTokenService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class RefreshTokenServiceImpl implements RefreshTokenService {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final int TOKEN_BYTE_LENGTH = 32;

    private final RefreshTokenRepository refreshTokenRepository;

    @Value("${jwt.refresh-duration:604800}")
    private long refreshDurationSeconds;

    @Override
    @Transactional
    public IssuedRefreshToken createRefreshToken(final User user) {
        String rawToken = generateOpaqueToken();
        Instant now = Instant.now();
        Instant expiry = now.plusSeconds(this.refreshDurationSeconds);

        RefreshToken entity = RefreshToken.builder()
                .tokenHash(sha256Hex(rawToken))
                .user(user)
                .expiryDate(expiry)
                .revoked(false)
                .createdAt(now)
                .build();

        this.refreshTokenRepository.save(entity);
        log.debug("Created refresh token for user '{}'", user.getUserName());

        return new IssuedRefreshToken(rawToken, Date.from(expiry));
    }

    @Override
    @Transactional
    public User verifyAndRotate(final String rawToken) {
        if (!StringUtils.hasText(rawToken)) {
            throw new BadRequestException("Refresh token must not be blank");
        }

        String tokenHash = sha256Hex(rawToken);
        RefreshToken refreshToken = this.refreshTokenRepository.findByTokenHash(tokenHash)
                .orElseThrow(() -> new BadRequestException("Invalid refresh token"));

        if (refreshToken.isRevoked()) {
            log.warn("Rejected revoked refresh token for user '{}'", refreshToken.getUser().getUserName());
            throw new BadRequestException("Refresh token has been revoked");
        }

        if (refreshToken.getExpiryDate().isBefore(Instant.now())) {
            log.warn("Rejected expired refresh token for user '{}'", refreshToken.getUser().getUserName());
            throw new BadRequestException("Refresh token has expired");
        }

        refreshToken.setRevoked(true);
        this.refreshTokenRepository.save(refreshToken);

        return refreshToken.getUser();
    }

    @Override
    @Transactional
    public void revokeToken(final String rawToken) {
        if (!StringUtils.hasText(rawToken)) {
            return;
        }
        String tokenHash = sha256Hex(rawToken);
        this.refreshTokenRepository.findByTokenHash(tokenHash).ifPresent(token -> {
            if (!token.isRevoked()) {
                token.setRevoked(true);
                this.refreshTokenRepository.save(token);
                log.info("Revoked refresh token for user '{}'", token.getUser().getUserName());
            }
        });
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
