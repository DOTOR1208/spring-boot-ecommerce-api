package com.ecommerce.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Date;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.test.util.ReflectionTestUtils;

import com.ecommerce.model.Role;
import com.ecommerce.model.User;
import com.ecommerce.security.CustomUserDetails;
import com.ecommerce.security.JwtPayload;

import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.MalformedJwtException;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;

class JwtUtilsTest {

    private static final String TEST_SECRET = "ZEdocGMwbHpRVVJsZG1Wc2IzQnRaVzUwUzJWNVJtOXlURzlqWVd4VVpYTjBhVzVuVDI1c2VVNXZkRVp2Y2xCeWIyUjFZM1JwYjI0eE1qTTBOUT09";
    private static final long TEST_DURATION = 3600L;
    private static final String TEST_FAMILY_ID = "11111111-1111-1111-1111-111111111111";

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
                .tokenVersion(0L)
                .build();

        this.userDetails = new CustomUserDetails(user);
    }

    @Test
    @DisplayName("generateToken - Should return valid compact JWT containing mandatory uid, fid, tv, jti, iat, exp")
    void generateToken_Success() {
        String token = jwtUtils.generateToken(userDetails, TEST_FAMILY_ID);

        assertNotNull(token);
        assertFalse(token.isBlank());
        String[] parts = token.split("\\.");
        assertEquals(3, parts.length, "JWT token must have 3 parts separated by dots");

        JwtPayload payload = jwtUtils.parseToken(token);
        assertEquals(1, payload.userId());
        assertEquals("johndoe", payload.username());
        assertEquals(TEST_FAMILY_ID, payload.familyId());
        assertEquals(0L, payload.tokenVersion());
        assertNotNull(payload.jti());
        assertNotNull(payload.issuedAt());
        assertNotNull(payload.expiration());
    }

    @Test
    @DisplayName("extractUsername - Should correctly extract subject from token")
    void extractUsername_Success() {
        String token = jwtUtils.generateToken(userDetails, TEST_FAMILY_ID);
        assertEquals("johndoe", jwtUtils.extractUsername(token));
    }

    @Test
    @DisplayName("extractExpiration - Should extract future expiration date")
    void extractExpiration_Success() {
        String token = jwtUtils.generateToken(userDetails, TEST_FAMILY_ID);
        Date expiration = jwtUtils.extractExpiration(token);
        assertNotNull(expiration);
        assertTrue(expiration.after(new Date()));
    }

    @Test
    @DisplayName("extractClaim - Should extract roles claim containing user role")
    void extractClaim_Roles_Success() {
        String token = jwtUtils.generateToken(userDetails, TEST_FAMILY_ID);

        @SuppressWarnings("unchecked")
        List<String> roles = jwtUtils.extractClaim(token, claims -> (List<String>) claims.get("roles"));

        assertNotNull(roles);
        assertEquals(1, roles.size());
        assertEquals("USER", roles.get(0));
    }

    @Test
    @DisplayName("validateToken - When token and UserDetails match, should return true")
    void validateToken_ValidTokenAndUser_ReturnsTrue() {
        String token = jwtUtils.generateToken(userDetails, TEST_FAMILY_ID);
        assertTrue(jwtUtils.validateToken(token, userDetails));
    }

    @Test
    @DisplayName("validateToken - When username or userId does not match, should return false")
    void validateToken_IdentityMismatch_ReturnsFalse() {
        String token = jwtUtils.generateToken(userDetails, TEST_FAMILY_ID);

        User differentUser = User.builder()
                .id(2)
                .userName("janedoe")
                .password("pass")
                .roles(List.of())
                .build();
        assertFalse(jwtUtils.validateToken(token, new CustomUserDetails(differentUser)));

        User sameNameDifferentId = User.builder()
                .id(99)
                .userName("johndoe")
                .password("pass")
                .roles(List.of())
                .build();
        assertFalse(jwtUtils.validateToken(token, new CustomUserDetails(sameNameDifferentId)));
    }

    @Test
    @DisplayName("validateToken - Strict DB equality rejects both stale (tv < db) and impossible future (tv > db) versions")
    void validateToken_StrictVersionEquality_RejectsOlderAndFutureVersions() {
        String tv1Token = jwtUtils.generateToken(userDetails, TEST_FAMILY_ID, 1L);

        // DB version 2 > token tv 1 -> rejected
        User dbAt2 = User.builder().id(1).userName("johndoe").password("p").roles(List.of()).tokenVersion(2L).build();
        assertFalse(jwtUtils.validateToken(tv1Token, new CustomUserDetails(dbAt2)));

        // DB version 0 < token tv 1 (impossible future tv) -> rejected!
        User dbAt0 = User.builder().id(1).userName("johndoe").password("p").roles(List.of()).tokenVersion(0L).build();
        assertFalse(jwtUtils.validateToken(tv1Token, new CustomUserDetails(dbAt0)));

        // DB version 1 == token tv 1 -> accepted
        User dbAt1 = User.builder().id(1).userName("johndoe").password("p").roles(List.of()).tokenVersion(1L).build();
        assertTrue(jwtUtils.validateToken(tv1Token, new CustomUserDetails(dbAt1)));
    }

    @Test
    @DisplayName("validateToken - When token is expired, should throw ExpiredJwtException")
    void validateToken_ExpiredToken_ThrowsExpiredJwtException() {
        ReflectionTestUtils.setField(this.jwtUtils, "jwtDuration", -60L);
        String expiredToken = jwtUtils.generateToken(userDetails, TEST_FAMILY_ID);
        assertThrows(ExpiredJwtException.class, () -> jwtUtils.validateToken(expiredToken, userDetails));
    }

    @Test
    @DisplayName("validateToken - When token signature is tampered, should throw JwtException")
    void validateToken_TamperedSignature_ThrowsJwtException() {
        String token = jwtUtils.generateToken(userDetails, TEST_FAMILY_ID);
        String tamperedToken = token.substring(0, token.length() - 5) + "abcde";
        assertThrows(JwtException.class, () -> jwtUtils.validateToken(tamperedToken, userDetails));
    }

    @Test
    @DisplayName("extractJti - Should extract non-blank unique JTI claim")
    void extractJti_ReturnsNonBlankUuid() {
        String token = jwtUtils.generateToken(userDetails, TEST_FAMILY_ID);
        String jti = jwtUtils.extractJti(token);
        assertNotNull(jti);
        assertFalse(jti.isBlank());
    }

    @Test
    @DisplayName("getRemainingExpirationMillis - Should return positive remaining TTL for valid token")
    void getRemainingExpirationMillis_ValidToken_ReturnsPositiveTtl() {
        String token = jwtUtils.generateToken(userDetails, TEST_FAMILY_ID);
        assertTrue(jwtUtils.getRemainingExpirationMillis(token) > 0);
    }

    @Test
    @DisplayName("validateToken - When user is soft-deleted (disabled), should return false")
    void validateToken_DisabledUser_ReturnsFalse() {
        String token = jwtUtils.generateToken(userDetails, TEST_FAMILY_ID);
        User deletedUser = User.builder()
                .id(1).userName("johndoe").password("encoded_pass").roles(List.of()).deleted(true).build();
        UserDetails disabledUserDetails = new CustomUserDetails(deletedUser);
        assertFalse(jwtUtils.validateToken(token, disabledUserDetails));
    }

    @Test
    @DisplayName("parseToken - Rejects tokens missing ANY mandatory claim (uid, fid, tv, jti, iat, exp, sub)")
    void parseToken_MissingEachMandatoryClaim_ThrowsMalformedJwtException() {
        long now = System.currentTimeMillis();
        var key = Keys.hmacShaKeyFor(Decoders.BASE64.decode(TEST_SECRET));
        Date iat = new Date(now);
        Date exp = new Date(now + 60_000L);
        String jti = UUID.randomUUID().toString();

        // Missing uid
        String missingUid = Jwts.builder().id(jti).subject("johndoe").claim("fid", TEST_FAMILY_ID).claim("tv", 0)
                .issuedAt(iat).expiration(exp).signWith(key).compact();
        // Missing fid
        String missingFid = Jwts.builder().id(jti).subject("johndoe").claim("uid", 1).claim("tv", 0)
                .issuedAt(iat).expiration(exp).signWith(key).compact();
        // Missing tv
        String missingTv = Jwts.builder().id(jti).subject("johndoe").claim("uid", 1).claim("fid", TEST_FAMILY_ID)
                .issuedAt(iat).expiration(exp).signWith(key).compact();
        // Missing jti
        String missingJti = Jwts.builder().subject("johndoe").claim("uid", 1).claim("fid", TEST_FAMILY_ID).claim("tv", 0)
                .issuedAt(iat).expiration(exp).signWith(key).compact();
        // Missing iat
        String missingIat = Jwts.builder().id(jti).subject("johndoe").claim("uid", 1).claim("fid", TEST_FAMILY_ID).claim("tv", 0)
                .expiration(exp).signWith(key).compact();
        // Missing exp
        String missingExp = Jwts.builder().id(jti).subject("johndoe").claim("uid", 1).claim("fid", TEST_FAMILY_ID).claim("tv", 0)
                .issuedAt(iat).signWith(key).compact();
        // Missing sub
        String missingSub = Jwts.builder().id(jti).claim("uid", 1).claim("fid", TEST_FAMILY_ID).claim("tv", 0)
                .issuedAt(iat).expiration(exp).signWith(key).compact();

        assertThrows(MalformedJwtException.class, () -> jwtUtils.parseToken(missingUid));
        assertThrows(MalformedJwtException.class, () -> jwtUtils.parseToken(missingFid));
        assertThrows(MalformedJwtException.class, () -> jwtUtils.parseToken(missingTv));
        assertThrows(MalformedJwtException.class, () -> jwtUtils.parseToken(missingJti));
        assertThrows(MalformedJwtException.class, () -> jwtUtils.parseToken(missingIat));
        assertThrows(MalformedJwtException.class, () -> jwtUtils.parseToken(missingExp));
        assertThrows(MalformedJwtException.class, () -> jwtUtils.parseToken(missingSub));
    }

    @Test
    @DisplayName("parseToken - Rejects malformed 'tv' and 'uid' claims")
    void parseToken_MalformedClaims_ThrowsMalformedJwtException() {
        long now = System.currentTimeMillis();
        var key = Keys.hmacShaKeyFor(Decoders.BASE64.decode(TEST_SECRET));
        Date iat = new Date(now);
        Date exp = new Date(now + 60_000L);

        String stringTv = Jwts.builder().id("b1").subject("johndoe").claim("uid", 1).claim("fid", TEST_FAMILY_ID)
                .claim("tv", "abc").issuedAt(iat).expiration(exp).signWith(key).compact();
        String negativeTv = Jwts.builder().id("b2").subject("johndoe").claim("uid", 1).claim("fid", TEST_FAMILY_ID)
                .claim("tv", -1).issuedAt(iat).expiration(exp).signWith(key).compact();
        String floatTv = Jwts.builder().id("b3").subject("johndoe").claim("uid", 1).claim("fid", TEST_FAMILY_ID)
                .claim("tv", 1.5).issuedAt(iat).expiration(exp).signWith(key).compact();
        String zeroUid = Jwts.builder().id("b4").subject("johndoe").claim("uid", 0).claim("fid", TEST_FAMILY_ID)
                .claim("tv", 0).issuedAt(iat).expiration(exp).signWith(key).compact();

        assertThrows(MalformedJwtException.class, () -> jwtUtils.parseToken(stringTv));
        assertThrows(MalformedJwtException.class, () -> jwtUtils.parseToken(negativeTv));
        assertThrows(MalformedJwtException.class, () -> jwtUtils.parseToken(floatTv));
        assertThrows(MalformedJwtException.class, () -> jwtUtils.parseToken(zeroUid));
    }
}
