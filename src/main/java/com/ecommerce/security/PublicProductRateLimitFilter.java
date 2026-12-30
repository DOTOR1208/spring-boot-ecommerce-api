package com.ecommerce.security;

import java.io.IOException;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import com.ecommerce.cache.ProductCacheProperties;
import com.ecommerce.cache.PublicProductRateLimiter;
import com.ecommerce.cache.PublicProductRateLimiter.RateLimitDecision;
import com.ecommerce.envelope.ErrorCode;
import com.ecommerce.envelope.ErrorResponse;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Ingress rate-limit filter for public catalog reads ({@code GET /api/products} and
 * {@code GET /api/products/**}).
 *
 * <p>Intentionally NOT annotated with {@code @Component}: instantiated and registered exclusively
 * inside {@link SecurityConfiguration} right before {@link JwtAuthenticationFilter} when
 * {@link PublicProductRateLimiter} is present, preventing duplicate servlet-container registration
 * while keeping {@code @WebMvcTest} slices cleanly decoupled.
 *
 * <p>Uses {@code request.getRemoteAddr()} by default to prevent {@code X-Forwarded-For} spoofing;
 * only trusts {@code X-Forwarded-For} when {@code app.cache.product.rate-limit-trust-proxy-headers=true}.
 */
public class PublicProductRateLimitFilter extends OncePerRequestFilter {

    private static final String HEADER_RATE_LIMIT_LIMIT = "X-RateLimit-Limit";
    private static final String HEADER_RATE_LIMIT_REMAINING = "X-RateLimit-Remaining";
    private static final String HEADER_X_FORWARDED_FOR = "X-Forwarded-For";
    private static final int MAX_CLIENT_KEY_LENGTH = 64;

    private final PublicProductRateLimiter rateLimiter;
    private final ProductCacheProperties properties;
    private final ObjectMapper objectMapper;

    public PublicProductRateLimitFilter(
            final PublicProductRateLimiter rateLimiter,
            final ProductCacheProperties properties,
            final ObjectMapper objectMapper) {
        this.rateLimiter = rateLimiter;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(final HttpServletRequest request) {
        if (!this.properties.isRateLimitEnabled()) {
            return true;
        }
        if (!HttpMethod.GET.matches(request.getMethod())) {
            return true;
        }
        String uri = request.getRequestURI();
        if (uri == null) {
            return true;
        }
        return !(uri.equals("/api/products") || uri.startsWith("/api/products/"));
    }

    @Override
    protected void doFilterInternal(
            final HttpServletRequest request,
            final HttpServletResponse response,
            final FilterChain filterChain) throws ServletException, IOException {

        String clientIp = resolveClientIp(request);
        RateLimitDecision decision = this.rateLimiter.evaluate(clientIp);

        if (!decision.failOpen()) {
            response.setHeader(HEADER_RATE_LIMIT_LIMIT, String.valueOf(decision.limit()));
            response.setHeader(HEADER_RATE_LIMIT_REMAINING, String.valueOf(decision.remaining()));
        }

        if (!decision.allowed()) {
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(decision.retryAfterSeconds()));
            ErrorResponse body = ErrorResponse.of(
                    ErrorCode.TOO_MANY_REQUESTS,
                    "cache",
                    "Too many product catalog requests. Please retry shortly."
            );
            this.objectMapper.writeValue(response.getWriter(), body);
            return;
        }

        filterChain.doFilter(request, response);
    }

    String resolveClientIp(final HttpServletRequest request) {
        if (this.properties.isRateLimitTrustProxyHeaders()) {
            String forwardedFor = request.getHeader(HEADER_X_FORWARDED_FOR);
            if (StringUtils.hasText(forwardedFor)) {
                int commaIdx = forwardedFor.indexOf(',');
                String candidate = (commaIdx >= 0 ? forwardedFor.substring(0, commaIdx) : forwardedFor).trim();
                if (StringUtils.hasText(candidate)) {
                    return sanitizeClientKey(candidate);
                }
            }
        }
        String remoteAddr = request.getRemoteAddr();
        return StringUtils.hasText(remoteAddr) ? sanitizeClientKey(remoteAddr.trim()) : "unknown";
    }

    private String sanitizeClientKey(final String raw) {
        String trimmed = raw.length() > MAX_CLIENT_KEY_LENGTH ? raw.substring(0, MAX_CLIENT_KEY_LENGTH) : raw;
        return trimmed.replaceAll("[^a-zA-Z0-9._:\\-]", "_");
    }
}
