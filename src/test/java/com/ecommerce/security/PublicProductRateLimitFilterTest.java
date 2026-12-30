package com.ecommerce.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import com.ecommerce.cache.ProductCacheProperties;
import com.ecommerce.cache.PublicProductRateLimiter;
import com.ecommerce.cache.PublicProductRateLimiter.RateLimitDecision;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.FilterChain;

@DisplayName("PublicProductRateLimitFilter Unit Tests (R5)")
class PublicProductRateLimitFilterTest {

    private PublicProductRateLimiter rateLimiter;
    private ProductCacheProperties properties;
    private ObjectMapper objectMapper;
    private PublicProductRateLimitFilter filter;

    @BeforeEach
    void setUp() {
        rateLimiter = mock(PublicProductRateLimiter.class);
        properties = new ProductCacheProperties();
        properties.setRateLimitEnabled(true);
        properties.setRateLimitTrustProxyHeaders(false);
        objectMapper = new ObjectMapper().findAndRegisterModules();
        filter = new PublicProductRateLimitFilter(rateLimiter, properties, objectMapper);
    }

    @Test
    @DisplayName("Allowed GET /api/products/{id} attaches X-RateLimit-* headers and invokes filter chain")
    void doFilter_AllowedProductGet_SetsHeadersAndContinues() throws Exception {
        when(rateLimiter.evaluate("192.0.2.10")).thenReturn(RateLimitDecision.allowed(200L, 199L));

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/products/42");
        req.setRemoteAddr("192.0.2.10");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(res.getHeader("X-RateLimit-Limit")).isEqualTo("200");
        assertThat(res.getHeader("X-RateLimit-Remaining")).isEqualTo("199");
        assertThat(res.getHeader(HttpHeaders.RETRY_AFTER)).isNull();
    }

    @Test
    @DisplayName("Rejected GET /api/products/{id} returns 429 JSON with Retry-After and stops chain")
    void doFilter_ExceededLimit_Returns429AndStopsChain() throws Exception {
        when(rateLimiter.evaluate("192.0.2.11")).thenReturn(RateLimitDecision.rejected(200L, 27L));

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/products/99");
        req.setRemoteAddr("192.0.2.11");
        MockHttpServletResponse res = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(req, res, chain);

        verify(chain, never()).doFilter(req, res);
        assertThat(res.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS.value());
        assertThat(res.getHeader(HttpHeaders.RETRY_AFTER)).isEqualTo("27");
        assertThat(res.getHeader("X-RateLimit-Limit")).isEqualTo("200");
        assertThat(res.getHeader("X-RateLimit-Remaining")).isEqualTo("0");

        JsonNode body = objectMapper.readTree(res.getContentAsString());
        assertThat(body.get("code").asText()).isEqualTo("TOO_MANY_REQUESTS");
        assertThat(body.get("domain").asText()).isEqualTo("cache");
    }

    @Test
    @DisplayName("Fail-open decision passes through without exposing synthetic rate-limit headers")
    void doFilter_FailOpen_ContinuesWithoutRateLimitHeaders() throws Exception {
        when(rateLimiter.evaluate("192.0.2.12")).thenReturn(RateLimitDecision.allowedFailOpen(200L));

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/products");
        req.setRemoteAddr("192.0.2.12");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(res.getHeader("X-RateLimit-Limit")).isNull();
        assertThat(res.getHeader("X-RateLimit-Remaining")).isNull();
    }

    @Test
    @DisplayName("Skips OPTIONS preflight, non-GET product mutations, and non-product routes")
    void doFilter_NonTargetRoutesAndMethods_AreSkipped() throws Exception {
        MockHttpServletRequest optionsReq = new MockHttpServletRequest("OPTIONS", "/api/products/1");
        MockHttpServletRequest postReq = new MockHttpServletRequest("POST", "/api/products");
        MockHttpServletRequest ordersReq = new MockHttpServletRequest("GET", "/api/orders");
        MockHttpServletRequest adminReq = new MockHttpServletRequest("GET", "/api/admin/cache/products/status");

        for (MockHttpServletRequest req : new MockHttpServletRequest[] {optionsReq, postReq, ordersReq, adminReq}) {
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(req, new MockHttpServletResponse(), chain);
            assertThat(chain.getRequest()).isNotNull();
        }
        verify(rateLimiter, never()).evaluate(anyString());
    }

    @Test
    @DisplayName("Default trust-proxy-headers=false ignores spoofed X-Forwarded-For; true uses first proxy entry")
    void resolveClientIp_RespectsTrustProxyHeadersFlag() {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/products/1");
        req.setRemoteAddr("10.0.0.5");
        req.addHeader("X-Forwarded-For", "203.0.113.77, 10.0.0.1");

        assertThat(filter.resolveClientIp(req)).isEqualTo("10.0.0.5");

        properties.setRateLimitTrustProxyHeaders(true);
        assertThat(filter.resolveClientIp(req)).isEqualTo("203.0.113.77");
    }
}
