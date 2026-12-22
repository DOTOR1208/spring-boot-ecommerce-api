package com.ecommerce.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Date;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.test.util.ReflectionTestUtils;

import com.ecommerce.model.Role;
import com.ecommerce.model.User;
import com.ecommerce.security.CustomUserDetails;

import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.MalformedJwtException;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;

class JwtUtilsTest {

    private static final String TEST_SECRET = "ZEdocGMwbHpRVVJsZG1Wc2IzQnRaVzUwUzJWNVJtOXlURzlqWVd4VVpYTjBhVzVuVDI1c2VVNXZkRVp2Y2xCeWIyUjFZM1JwYjI0eE1qTTBOUT09";
    private static final long TEST_DURATION = 3600L;

    private JwtUtils jwtUtils;
    private CustomUserDetails userDetails;

    @BeforeEach
    void setUp() {
        this.jwtUtils = new JwtUtils();
        ReflectionTestUtils.setField(this.jwtUtils, "jwtSecret", TEST_SECRET);
        ReflectionTestUtils.setField(this.jwtUtils, "jwtDuration", TEST_DURATION);

        Role userRole = Role.builder().id(1).name("USER").build();
        User user = User.builder()
                .id(1)
                .userName("johndoe")
                .password("encoded_pass")
                .roles(List.of(userRole))
                .deleted(false)
                .build();

        this.userDetails = new CustomUserDetails(user);
    }

    @Test
    @DisplayName("generateToken - Should return valid compact JWT with 3 segments")
    void generateToken_Success() {
        String token = jwtUtils.generateToken(userDetails);

        assertNotNull(token);
        assertFalse(token.isBlank());
        String[] parts = token.split("\\.");
        assertEquals(3, parts.length, "JWT token must have 3 parts separated by dots");
    }

    @Test
    @DisplayName("extractUsername - Should correctly extract subject from token")
    void extractUsername_Success() {
        String token = jwtUtils.generateToken(userDetails);

        String username = jwtUtils.extractUsername(token);

        assertEquals("johndoe", username);
    }

    @Test
    @DisplayName("extractExpiration - Should extract future expiration date")
    void extractExpiration_Success() {
        String token = jwtUtils.generateToken(userDetails);

        Date expiration = jwtUtils.extractExpiration(token);

        assertNotNull(expiration);
        assertTrue(expiration.after(new Date()), "Expiration date must be in the future");
    }

    @Test
    @DisplayName("extractClaim - Should extract roles claim containing user role")
    void extractClaim_Roles_Success() {
        String token = jwtUtils.generateToken(userDetails);

        @SuppressWarnings("unchecked")
        List<String> roles = jwtUtils.extractClaim(token, claims -> (List<String>) claims.get("roles"));

        assertNotNull(roles);
        assertEquals(1, roles.size());
        assertEquals("USER", roles.get(0));
    }

    @Test
    @DisplayName("validateToken - When token and UserDetails match, should return true")
    void validateToken_ValidTokenAndUser_ReturnsTrue() {
        String token = jwtUtils.generateToken(userDetails);

        boolean isValid = jwtUtils.validateToken(token, userDetails);

        assertTrue(isValid);
    }

    @Test
    @DisplayName("validateToken - When username does not match, should return false")
    void validateToken_UsernameMismatch_ReturnsFalse() {
        String token = jwtUtils.generateToken(userDetails);

        User anotherUser = User.builder()
                .id(2)
                .userName("janedoe")
                .password("pass")
                .roles(List.of())
                .build();
        UserDetails anotherUserDetails = new CustomUserDetails(anotherUser);

        boolean isValid = jwtUtils.validateToken(token, anotherUserDetails);

        assertFalse(isValid);
    }

    @Test
    @DisplayName("validateToken - When token is expired, should throw ExpiredJwtException")
    void validateToken_ExpiredToken_ThrowsExpiredJwtException() {
        // Set negative duration to generate already-expired token
        ReflectionTestUtils.setField(this.jwtUtils, "jwtDuration", -60L);
        String expiredToken = jwtUtils.generateToken(userDetails);

        assertThrows(ExpiredJwtException.class, () -> jwtUtils.validateToken(expiredToken, userDetails));
    }

    @Test
    @DisplayName("validateToken - When token signature is tampered, should throw JwtException")
    void validateToken_TamperedSignature_ThrowsJwtException() {
        String token = jwtUtils.generateToken(userDetails);
        String tamperedToken = token.substring(0, token.length() - 5) + "abcde";

        assertThrows(JwtException.class, () -> jwtUtils.validateToken(tamperedToken, userDetails));
    }

    @Test
    @DisplayName("extractJti - Should extract non-blank unique JTI claim")
    void extractJti_ReturnsNonBlankUuid() {
        String token = jwtUtils.generateToken(userDetails);

        String jti = jwtUtils.extractJti(token);

        assertNotNull(jti);
        assertFalse(jti.isBlank());
    }

    @Test
    @DisplayName("getRemainingExpirationMillis - Should return positive remaining TTL for valid token")
    void getRemainingExpirationMillis_ValidToken_ReturnsPositiveTtl() {
        String token = jwtUtils.generateToken(userDetails);

        long remaining = jwtUtils.getRemainingExpirationMillis(token);

        assertTrue(remaining > 0);
    }

    @Test
    @DisplayName("validateToken - When user is soft-deleted (disabled), should return false")
    void validateToken_DisabledUser_ReturnsFalse() {
        String token = jwtUtils.generateToken(userDetails);

        User deletedUser = User.builder()
                .id(1)
                .userName("johndoe")
                .password("encoded_pass")
                .roles(List.of())
                .deleted(true)
                .build();
        UserDetails disabledUserDetails = new CustomUserDetails(deletedUser);

        assertFalse(jwtUtils.validateToken(token, disabledUserDetails));
    }

    @Test
    @DisplayName("TV6: parseToken - Legacy JWT without 'tv' claim defaults to version 0 (valid at v=0, rejected at v=1)")
    void parseToken_LegacyTokenWithoutTvClaim_DefaultsToZero() {
        long now = System.currentTimeMillis();
        String legacyToken = Jwts.builder()
                .id("legacy-jti")
                .subject("johndoe")
                .issuedAt(new Date(now))
                .expiration(new Date(now + 60_000L))
                .signWith(Keys.hmacShaKeyFor(Decoders.BASE64.decode(TEST_SECRET)))
                .compact();

        var payload = jwtUtils.parseToken(legacyToken);
        assertEquals(0L, payload.tokenVersion());
        assertTrue(jwtUtils.isTokenValid(payload, userDetails));

        User bumpedUser = User.builder()
                .id(1)
                .userName("johndoe")
                .password("encoded_pass")
                .roles(List.of())
                .deleted(false)
                .tokenVersion(1L)
                .build();
        assertFalse(jwtUtils.isTokenValid(payload, new CustomUserDetails(bumpedUser)));
    }

    @Test
    @DisplayName("TV6: parseToken - Rejects malformed 'tv' claims (string, negative, float)")
    void parseToken_MalformedTvClaim_ThrowsMalformedJwtException() {
        long now = System.currentTimeMillis();
        var key = Keys.hmacShaKeyFor(Decoders.BASE64.decode(TEST_SECRET));

        String stringTv = Jwts.builder()
                .id("bad-1").subject("johndoe").claim("tv", "not-a-number")
                .issuedAt(new Date(now)).expiration(new Date(now + 60_000L)).signWith(key).compact();
        String negativeTv = Jwts.builder()
                .id("bad-2").subject("johndoe").claim("tv", -1)
                .issuedAt(new Date(now)).expiration(new Date(now + 60_000L)).signWith(key).compact();
        String floatTv = Jwts.builder()
                .id("bad-3").subject("johndoe").claim("tv", 1.5)
                .issuedAt(new Date(now)).expiration(new Date(now + 60_000L)).signWith(key).compact();

        assertThrows(MalformedJwtException.class, () -> jwtUtils.parseToken(stringTv));
        assertThrows(MalformedJwtException.class, () -> jwtUtils.parseToken(negativeTv));
        assertThrows(MalformedJwtException.class, () -> jwtUtils.parseToken(floatTv));
    }
}
