package com.ecommerce.security;

import java.io.IOException;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.lang.NonNull;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import com.ecommerce.envelope.ErrorCode;
import com.ecommerce.envelope.ErrorResponse;
import com.ecommerce.repository.TokenFamilyRepository;
import com.ecommerce.service.AuthProjectionRecoveryService;
import com.ecommerce.service.ProjectionAuthDecision;
import com.ecommerce.service.TokenBlacklistService;
import com.ecommerce.utils.JwtUtils;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final int RETRY_AFTER_MIN_SECONDS = 1;
    private static final int RETRY_AFTER_MAX_SECONDS = 3;

    private final JwtUtils jwtUtils;
    private final UserDetailsService userDetailsService;
    private final TokenBlacklistService tokenBlacklistService;
    private final TokenFamilyRepository tokenFamilyRepository;
    private final AuthProjectionRecoveryService recoveryService;
    private final ObjectMapper objectMapper;

    @Autowired
    public JwtAuthenticationFilter(
            final JwtUtils jwtUtils,
            final UserDetailsService userDetailsService,
            final TokenBlacklistService tokenBlacklistService,
            final ObjectProvider<TokenFamilyRepository> tokenFamilyRepositoryProvider,
            final ObjectProvider<AuthProjectionRecoveryService> recoveryServiceProvider,
            final ObjectProvider<ObjectMapper> objectMapperProvider) {
        this(
                jwtUtils,
                userDetailsService,
                tokenBlacklistService,
                tokenFamilyRepositoryProvider.getIfAvailable(),
                recoveryServiceProvider.getIfAvailable(),
                objectMapperProvider.getIfAvailable(() -> new ObjectMapper().findAndRegisterModules())
        );
    }

    JwtAuthenticationFilter(
            final JwtUtils jwtUtils,
            final UserDetailsService userDetailsService,
            final TokenBlacklistService tokenBlacklistService,
            final TokenFamilyRepository tokenFamilyRepository,
            final AuthProjectionRecoveryService recoveryService,
            final ObjectMapper objectMapper) {
        this.jwtUtils = jwtUtils;
        this.userDetailsService = userDetailsService;
        this.tokenBlacklistService = tokenBlacklistService;
        this.tokenFamilyRepository = tokenFamilyRepository;
        this.recoveryService = recoveryService;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper().findAndRegisterModules();
    }

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull FilterChain filterChain) throws ServletException, IOException {

        String token = getTokenFromRequest(request);

        if (StringUtils.hasText(token)) {
            boolean failClosed503 = authenticateFromToken(token, request);
            if (failClosed503) {
                writeServiceUnavailableResponse(response);
                return;
            }
        }

        filterChain.doFilter(request, response);
    }

    /**
     * @return {@code true} if the request must be short-circuited with HTTP 503 Service Unavailable
     *         (projection unready, missing epoch, Auth Redis unavailable, or DEGRADED DB fallback unavailable).
     */
    private boolean authenticateFromToken(final String token, final HttpServletRequest request) {
        JwtPayload payload;
        try {
            payload = this.jwtUtils.parseToken(token);
        } catch (Exception ex) {
            log.warn("Cannot parse JWT token: {}", ex.getMessage());
            return false;
        }

        ProjectionAuthDecision decision;
        try {
            decision = this.tokenBlacklistService.evaluateTokenStatus(
                    payload.familyId(), payload.userId(), payload.tokenVersion());
        } catch (DataAccessException ex) {
            log.error("Auth Redis unavailable — failing closed with 503 for JWT authentication: {}", ex.getMessage());
            return true;
        } catch (Exception ex) {
            log.error("Unexpected error checking Auth Redis projection — failing closed with 503: {}", ex.getMessage());
            return true;
        }

        if (decision == ProjectionAuthDecision.UNAVAILABLE_503) {
            if (this.recoveryService != null) {
                this.recoveryService.triggerRecoveryAsync();
            }
            return true;
        }

        if (decision == ProjectionAuthDecision.REVOKED) {
            return false;
        }

        if (decision == ProjectionAuthDecision.DEGRADED_CHECK_DB) {
            if (this.tokenFamilyRepository == null) {
                log.error("TokenFamilyRepository unavailable during DEGRADED fallback — failing closed with 503");
                return true;
            }
            try {
                if (this.tokenFamilyRepository.existsByFamilyIdAndRevokedTrue(payload.familyId())) {
                    log.warn("DEGRADED DB fallback rejected JWT belonging to revoked family '{}'", payload.familyId());
                    return false;
                }
            } catch (DataAccessException ex) {
                log.error("MySQL unavailable during DEGRADED family fallback — failing closed with 503: {}", ex.getMessage());
                return true;
            }
        }

        try {
            String username = payload.username();
            if (username != null && SecurityContextHolder.getContext().getAuthentication() == null) {
                UserDetails userDetails = this.userDetailsService.loadUserByUsername(username);

                if (this.jwtUtils.isTokenValid(payload, userDetails)) {
                    UsernamePasswordAuthenticationToken authenticationToken =
                            new UsernamePasswordAuthenticationToken(userDetails, null, userDetails.getAuthorities());
                    authenticationToken.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));

                    SecurityContextHolder.getContext().setAuthentication(authenticationToken);
                }
            }
        } catch (Exception ex) {
            log.warn("Cannot set user authentication from JWT token: {}", ex.getMessage());
        }
        return false;
    }

    private void writeServiceUnavailableResponse(final HttpServletResponse response) throws IOException {
        int retryAfterSeconds = ThreadLocalRandom.current()
                .nextInt(RETRY_AFTER_MIN_SECONDS, RETRY_AFTER_MAX_SECONDS + 1);
        response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds));
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");

        ErrorResponse errorResponse = ErrorResponse.of(
                ErrorCode.SERVICE_UNAVAILABLE,
                "auth",
                "Authentication service is temporarily unavailable while synchronizing security state. Please retry shortly."
        );
        this.objectMapper.writeValue(response.getOutputStream(), errorResponse);
    }

    private String getTokenFromRequest(final HttpServletRequest request) {
        String bearerToken = request.getHeader("Authorization");

        if (StringUtils.hasText(bearerToken) && bearerToken.startsWith("Bearer ")) {
            return bearerToken.substring(7);
        }

        return null;
    }
}
