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

    public String generateToken(final CustomUserDetails user) {
        return generateToken(user, null, user.getTokenVersion());
    }

    public String generateToken(final CustomUserDetails user, final String familyId) {
        return generateToken(user, familyId, user.getTokenVersion());
    }

    public String generateToken(final CustomUserDetails user, final String familyId, final long tokenVersion) {
        Map<String, Object> claims = new HashMap<>();
        long nowMillis = System.currentTimeMillis();
        Date now = new Date(nowMillis);
        Date expirationDate = new Date(nowMillis + 1000L * jwtDuration);

        var builder = Jwts.builder()
                .claims(claims)
                .id(UUID.randomUUID().toString())
                .subject(user.getUsername())
                .claim("roles", user.getRoles().stream().map(Role::getName).toList())
                .claim("tv", tokenVersion)
                .issuedAt(now)
                .expiration(expirationDate)
                .signWith(getSignKey());

        if (familyId != null) {
            builder.claim("fid", familyId);
        }

        return builder.compact();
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
        long tokenVersion = extractTokenVersion(claims);

        return new JwtPayload(
                claims.getId(),
                claims.getSubject(),
                claims.get("fid", String.class),
                claims.getIssuedAt(),
                tokenVersion,
                claims.getExpiration()
        );
    }

    private long extractTokenVersion(final Claims claims) {
        if (!claims.containsKey("tv")) {
            return 0L;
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
        boolean versionValid = !(userDetails instanceof CustomUserDetails custom)
                || payload.tokenVersion() >= custom.getTokenVersion();
        return payload.username() != null
                && payload.username().equals(userDetails.getUsername())
                && userDetails.isEnabled()
                && !payload.isExpired()
                && versionValid;
    }
}
