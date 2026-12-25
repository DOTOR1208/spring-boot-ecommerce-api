package com.ecommerce.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.util.Date;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;

import com.ecommerce.model.Role;
import com.ecommerce.model.User;
import com.ecommerce.repository.TokenFamilyRepository;
import com.ecommerce.service.AuthProjectionRecoveryService;
import com.ecommerce.service.ProjectionAuthDecision;
import com.ecommerce.service.TokenBlacklistService;
import com.ecommerce.utils.JwtUtils;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.jsonwebtoken.JwtException;
import jakarta.servlet.ServletException;

@ExtendWith(MockitoExtension.class)
class JwtAuthenticationFilterTest {

    @Mock
    private JwtUtils jwtUtils;

    @Mock
    private UserDetailsService userDetailsService;

    @Mock
    private TokenBlacklistService tokenBlacklistService;

    @Mock
    private TokenFamilyRepository tokenFamilyRepository;

    @Mock
    private AuthProjectionRecoveryService recoveryService;

    private JwtAuthenticationFilter filter;
    private UserDetails userDetails;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        this.filter = new JwtAuthenticationFilter(
                this.jwtUtils,
                this.userDetailsService,
                this.tokenBlacklistService,
                this.tokenFamilyRepository,
                this.recoveryService,
                new ObjectMapper().findAndRegisterModules()
        );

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

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("doFilter - When valid Bearer token and READY projection, sets authentication without family DB query")
    void doFilter_ValidBearerToken_SetsSecurityContext() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer valid.jwt.token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain filterChain = new MockFilterChain();

        long now = System.currentTimeMillis();
        JwtPayload payload = new JwtPayload("jti-valid", 1, "johndoe", "fam-1", new Date(now), 0L, new Date(now + 60_000L));
        when(jwtUtils.parseToken("valid.jwt.token")).thenReturn(payload);
        when(tokenBlacklistService.evaluateTokenStatus("fam-1", 1, 0L)).thenReturn(ProjectionAuthDecision.ALLOWED);
        when(userDetailsService.loadUserByUsername("johndoe")).thenReturn(userDetails);
        when(jwtUtils.isTokenValid(payload, userDetails)).thenReturn(true);

        filter.doFilter(request, response, filterChain);

        assertNotNull(SecurityContextHolder.getContext().getAuthentication());
        assertEquals("johndoe", SecurityContextHolder.getContext().getAuthentication().getName());
        verify(tokenFamilyRepository, never()).existsByFamilyIdAndRevokedTrue(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("doFilter - When no Authorization header present, continues chain without touching Auth Redis")
    void doFilter_NoAuthorizationHeader_ContinuesChain() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain filterChain = mock(MockFilterChain.class);

        filter.doFilter(request, response, filterChain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(filterChain, times(1)).doFilter(request, response);
        verify(tokenBlacklistService, never()).evaluateTokenStatus(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    @DisplayName("doFilter - When non-Bearer Authorization header provided, continues chain without authentication")
    void doFilter_NonBearerHeader_ContinuesChain() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Basic dXNlcjpwYXNz");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain filterChain = mock(MockFilterChain.class);

        filter.doFilter(request, response, filterChain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(filterChain, times(1)).doFilter(request, response);
    }

    @Test
    @DisplayName("doFilter - When token is invalid, catches exception and continues chain safely")
    void doFilter_InvalidToken_CatchesExceptionAndContinuesChain() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer invalid.jwt.token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain filterChain = mock(MockFilterChain.class);

        when(jwtUtils.parseToken("invalid.jwt.token")).thenThrow(new JwtException("Signature mismatch"));

        filter.doFilter(request, response, filterChain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(filterChain, times(1)).doFilter(request, response);
    }

    @Test
    @DisplayName("doFilter - When token is REVOKED in Auth Redis, rejects authentication")
    void doFilter_RevokedToken_DoesNotSetSecurityContext() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer revoked.jwt.token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain filterChain = mock(MockFilterChain.class);

        long now = System.currentTimeMillis();
        JwtPayload payload = new JwtPayload("jti-revoked", 1, "johndoe", "fam-1", new Date(now), 0L, new Date(now + 60_000L));
        when(jwtUtils.parseToken("revoked.jwt.token")).thenReturn(payload);
        when(tokenBlacklistService.evaluateTokenStatus("fam-1", 1, 0L)).thenReturn(ProjectionAuthDecision.REVOKED);

        filter.doFilter(request, response, filterChain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(filterChain, times(1)).doFilter(request, response);
        verify(userDetailsService, never()).loadUserByUsername(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("doFilter - When Auth Redis throws DataAccessException, fails closed with 503 + jittered Retry-After and 0 DB queries")
    void doFilter_AuthRedisUnavailable_FailsClosedWith503() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer valid.jwt.token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain filterChain = mock(MockFilterChain.class);

        long now = System.currentTimeMillis();
        JwtPayload payload = new JwtPayload("jti-valid", 1, "johndoe", "fam-1", new Date(now), 1L, new Date(now + 60_000L));
        when(jwtUtils.parseToken("valid.jwt.token")).thenReturn(payload);
        when(tokenBlacklistService.evaluateTokenStatus("fam-1", 1, 1L))
                .thenThrow(new DataAccessResourceFailureException("Auth Redis connection refused"));

        filter.doFilter(request, response, filterChain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        assertEquals(503, response.getStatus());
        int retryAfter = Integer.parseInt(response.getHeader(HttpHeaders.RETRY_AFTER));
        assertTrue(retryAfter >= 1 && retryAfter <= 3);
        verify(filterChain, never()).doFilter(request, response);
        verify(userDetailsService, never()).loadUserByUsername(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("doFilter - When projection is UNAVAILABLE_503 (unready/missing epoch), returns 503 and triggers async recovery")
    void doFilter_ProjectionUnready_Returns503AndTriggersAsyncRecovery() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer valid.jwt.token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain filterChain = mock(MockFilterChain.class);

        long now = System.currentTimeMillis();
        JwtPayload payload = new JwtPayload("jti-valid", 1, "johndoe", "fam-1", new Date(now), 0L, new Date(now + 60_000L));
        when(jwtUtils.parseToken("valid.jwt.token")).thenReturn(payload);
        when(tokenBlacklistService.evaluateTokenStatus("fam-1", 1, 0L))
                .thenReturn(ProjectionAuthDecision.UNAVAILABLE_503);

        filter.doFilter(request, response, filterChain);

        assertEquals(503, response.getStatus());
        assertNotNull(response.getHeader(HttpHeaders.RETRY_AFTER));
        verify(recoveryService, times(1)).triggerRecoveryAsync();
        verify(filterChain, never()).doFilter(request, response);
        verify(userDetailsService, never()).loadUserByUsername(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("doFilter - In DEGRADED mode, falls back to MySQL tokenFamilyRepository and blocks revoked family / allows active family")
    void doFilter_DegradedMode_FallsBackToMySqlFamilyCheck() throws ServletException, IOException {
        long now = System.currentTimeMillis();
        JwtPayload payload = new JwtPayload("jti-deg", 1, "johndoe", "fam-deg", new Date(now), 0L, new Date(now + 60_000L));
        when(jwtUtils.parseToken("deg.jwt.token")).thenReturn(payload);
        when(tokenBlacklistService.evaluateTokenStatus("fam-deg", 1, 0L))
                .thenReturn(ProjectionAuthDecision.DEGRADED_CHECK_DB);

        // 1. Revoked in DB -> rejected (no SecurityContext)
        when(tokenFamilyRepository.existsByFamilyIdAndRevokedTrue("fam-deg")).thenReturn(true);
        MockHttpServletRequest req1 = new MockHttpServletRequest();
        req1.addHeader("Authorization", "Bearer deg.jwt.token");
        filter.doFilter(req1, new MockHttpServletResponse(), new MockFilterChain());
        assertNull(SecurityContextHolder.getContext().getAuthentication());

        // 2. Active in DB -> authenticated
        when(tokenFamilyRepository.existsByFamilyIdAndRevokedTrue("fam-deg")).thenReturn(false);
        when(userDetailsService.loadUserByUsername("johndoe")).thenReturn(userDetails);
        when(jwtUtils.isTokenValid(payload, userDetails)).thenReturn(true);
        MockHttpServletRequest req2 = new MockHttpServletRequest();
        req2.addHeader("Authorization", "Bearer deg.jwt.token");
        filter.doFilter(req2, new MockHttpServletResponse(), new MockFilterChain());
        assertNotNull(SecurityContextHolder.getContext().getAuthentication());

        // 3. DB unavailable during DEGRADED fallback -> fail-closed 503
        SecurityContextHolder.clearContext();
        when(tokenFamilyRepository.existsByFamilyIdAndRevokedTrue("fam-deg"))
                .thenThrow(new DataAccessResourceFailureException("MySQL unreachable"));
        MockHttpServletRequest req3 = new MockHttpServletRequest();
        req3.addHeader("Authorization", "Bearer deg.jwt.token");
        MockHttpServletResponse res3 = new MockHttpServletResponse();
        filter.doFilter(req3, res3, new MockFilterChain());
        assertEquals(503, res3.getStatus());
    }

    @Test
    @DisplayName("doFilter - When downstream filter throws on revoked token, calls doFilter only once and propagates")
    void doFilter_BlacklistedTokenAndDownstreamThrows_CallsDoFilterOnceAndPropagates() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer blacklisted.jwt.token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain filterChain = mock(MockFilterChain.class);

        long now = System.currentTimeMillis();
        JwtPayload payload = new JwtPayload("jti-revoked", 1, "johndoe", "fam-1", new Date(now), 0L, new Date(now + 60_000L));
        when(jwtUtils.parseToken("blacklisted.jwt.token")).thenReturn(payload);
        when(tokenBlacklistService.evaluateTokenStatus("fam-1", 1, 0L)).thenReturn(ProjectionAuthDecision.REVOKED);
        doThrow(new ServletException("Downstream error")).when(filterChain).doFilter(request, response);

        assertThrows(ServletException.class, () -> filter.doFilter(request, response, filterChain));

        verify(filterChain, times(1)).doFilter(request, response);
    }
}
