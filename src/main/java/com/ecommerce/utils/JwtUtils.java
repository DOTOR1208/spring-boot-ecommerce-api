package com.ecommerce.utils;

import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import javax.crypto.SecretKey;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import com.ecommerce.model.Role;
import com.ecommerce.security.CustomUserDetails;
import com.ecommerce.security.JwtPayload;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.MalformedJwtException;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;

@Component
public class JwtUtils {

    @Value("${jwt.secret}")
    private String jwtSecret;

    @Value("${jwt.duration}")
    private long jwtDuration;

    public String generateToken(final CustomUserDetails user, final String familyId) {
        return generateToken(user, familyId, user.getTokenVersion());
    }

    public String generateToken(final CustomUserDetails user, final String familyId, final long tokenVersion) {
        if (user == null || user.getId() == null || user.getId() <= 0) {
            throw new IllegalArgumentException("User ID must be positive when generating a JWT");
        }
        if (!StringUtils.hasText(familyId)) {
            throw new IllegalArgumentException("Family ID must not be blank when generating a JWT");
        }
        if (tokenVersion < 0L) {
            throw new IllegalArgumentException("Token version must be non-negative");
        }

        Map<String, Object> claims = new HashMap<>();
        long nowMillis = System.currentTimeMillis();
        Date now = new Date(nowMillis);
        Date expirationDate = new Date(nowMillis + 1000L * jwtDuration);

        return Jwts.builder()
                .claims(claims)
                .id(UUID.randomUUID().toString())
                .subject(user.getUsername())
                .claim("uid", user.getId())
                .claim("fid", familyId)
                .claim("tv", tokenVersion)
                .claim("roles", user.getRoles().stream().map(Role::getName).toList())
                .issuedAt(now)
                .expiration(expirationDate)
                .signWith(getSignKey())
                .compact();
    }

    private SecretKey getSignKey() {
        byte[] keyBytes = Decoders.BASE64.decode(this.jwtSecret);
        return Keys.hmacShaKeyFor(keyBytes);
    }

    public String extractUsername(String token) {
        return extractClaim(token, Claims::getSubject);
    }

    public Date extractExpiration(String token) {
        return extractClaim(token, Claims::getExpiration);
    }

    public String extractJti(String token) {
        return extractClaim(token, Claims::getId);
    }

    public JwtPayload parseToken(final String token) {
        final Claims claims = extractAllClaims(token);

        String jti = claims.getId();
        if (!StringUtils.hasText(jti)) {
            throw new MalformedJwtException("JWT missing mandatory 'jti' claim");
        }

        String subject = claims.getSubject();
        if (!StringUtils.hasText(subject)) {
            throw new MalformedJwtException("JWT missing mandatory 'sub' claim");
        }

        Integer userId = extractMandatoryUserId(claims);

        Object rawFid = claims.get("fid");
        if (!(rawFid instanceof String familyId) || !StringUtils.hasText(familyId)) {
            throw new MalformedJwtException("JWT missing or invalid mandatory 'fid' claim");
        }

        long tokenVersion = extractMandatoryTokenVersion(claims);

        Date issuedAt = claims.getIssuedAt();
        if (issuedAt == null) {
            throw new MalformedJwtException("JWT missing mandatory 'iat' claim");
        }

        Date expiration = claims.getExpiration();
        if (expiration == null) {
            throw new MalformedJwtException("JWT missing mandatory 'exp' claim");
        }

        return new JwtPayload(
                jti,
                userId,
                subject,
                familyId,
                issuedAt,
                tokenVersion,
                expiration
        );
    }

    private Integer extractMandatoryUserId(final Claims claims) {
        if (!claims.containsKey("uid")) {
            throw new MalformedJwtException("JWT missing mandatory 'uid' claim");
        }
        Object rawUid = claims.get("uid");
        if (rawUid instanceof Integer intVal && intVal > 0) {
            return intVal;
        }
        if (rawUid instanceof Long longVal && longVal > 0L && longVal <= Integer.MAX_VALUE) {
            return longVal.intValue();
        }
        throw new MalformedJwtException("JWT 'uid' claim must be a positive integer");
    }

    private long extractMandatoryTokenVersion(final Claims claims) {
        if (!claims.containsKey("tv")) {
            throw new MalformedJwtException("JWT missing mandatory 'tv' claim");
        }
        Object rawTv = claims.get("tv");
        if (rawTv instanceof Integer intVal) {
            if (intVal < 0) {
                throw new MalformedJwtException("JWT 'tv' claim must be non-negative");
            }
            return intVal.longValue();
        }
        if (rawTv instanceof Long longVal) {
            if (longVal < 0L) {
                throw new MalformedJwtException("JWT 'tv' claim must be non-negative");
            }
            return longVal;
        }
        throw new MalformedJwtException("JWT 'tv' claim must be a non-negative integer");
    }

    public long getRemainingExpirationMillis(String token) {
        return parseToken(token).getRemainingExpirationMillis();
    }

    public <T> T extractClaim(String token, Function<Claims, T> claimsResolver) {
        final Claims claims = extractAllClaims(token);
        return claimsResolver.apply(claims);
    }

    private Claims extractAllClaims(String token) {
        return Jwts.parser()
                .verifyWith(getSignKey())
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    public boolean isTokenExpired(String token) {
        return extractExpiration(token).before(new Date());
    }

    public boolean validateToken(String token, UserDetails userDetails) {
        return isTokenValid(parseToken(token), userDetails);
    }

    public boolean isTokenValid(final JwtPayload payload, final UserDetails userDetails) {
        boolean identityAndVersionValid = !(userDetails instanceof CustomUserDetails custom)
                || (payload.userId() != null
                        && payload.userId().equals(custom.getId())
                        && payload.tokenVersion() == custom.getTokenVersion());
        return payload.username() != null
                && payload.username().equals(userDetails.getUsername())
                && userDetails.isEnabled()
                && !payload.isExpired()
                && identityAndVersionValid;
    }
}
