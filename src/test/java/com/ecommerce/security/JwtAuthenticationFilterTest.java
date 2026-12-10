package com.ecommerce.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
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
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;

import com.ecommerce.model.Role;
import com.ecommerce.model.User;
import com.ecommerce.service.TokenBlacklistService;
import com.ecommerce.utils.JwtUtils;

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

    @InjectMocks
    private JwtAuthenticationFilter filter;

    private UserDetails userDetails;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();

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
    @DisplayName("doFilter - When valid Bearer token provided, sets authentication in SecurityContext")
    void doFilter_ValidBearerToken_SetsSecurityContext() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer valid.jwt.token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain filterChain = new MockFilterChain();

        long now = System.currentTimeMillis();
        JwtPayload payload = new JwtPayload("jti-valid", "johndoe", "fam-1", new Date(now), now, new Date(now + 60_000L));
        when(jwtUtils.parseToken("valid.jwt.token")).thenReturn(payload);
        when(tokenBlacklistService.isTokenBlacklisted("jti-valid")).thenReturn(false);
        when(tokenBlacklistService.isFamilyRevoked("fam-1")).thenReturn(false);
        when(tokenBlacklistService.isIssuedBeforeRevocation("johndoe", now)).thenReturn(false);
        when(userDetailsService.loadUserByUsername("johndoe")).thenReturn(userDetails);
        when(jwtUtils.isTokenValid(payload, userDetails)).thenReturn(true);

        filter.doFilter(request, response, filterChain);

        assertNotNull(SecurityContextHolder.getContext().getAuthentication());
        assertEquals("johndoe", SecurityContextHolder.getContext().getAuthentication().getName());
        verify(jwtUtils, times(1)).parseToken("valid.jwt.token");
    }

    @Test
    @DisplayName("doFilter - When no Authorization header present, continues chain without authentication")
    void doFilter_NoAuthorizationHeader_ContinuesChain() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain filterChain = mock(MockFilterChain.class);

        filter.doFilter(request, response, filterChain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(filterChain, times(1)).doFilter(request, response);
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
    @DisplayName("doFilter - When token JTI is blacklisted, rejects authentication and continues chain")
    void doFilter_BlacklistedToken_DoesNotSetSecurityContext() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer blacklisted.jwt.token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain filterChain = mock(MockFilterChain.class);

        long now = System.currentTimeMillis();
        JwtPayload payload = new JwtPayload("jti-revoked", "johndoe", "fam-1", new Date(now), now, new Date(now + 60_000L));
        when(jwtUtils.parseToken("blacklisted.jwt.token")).thenReturn(payload);
        when(tokenBlacklistService.isTokenBlacklisted("jti-revoked")).thenReturn(true);

        filter.doFilter(request, response, filterChain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(filterChain, times(1)).doFilter(request, response);
    }

    @Test
    @DisplayName("doFilter - When token was issued before password/session revocation, rejects authentication")
    void doFilter_IssuedBeforeRevocation_DoesNotSetSecurityContext() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer revoked.session.token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain filterChain = mock(MockFilterChain.class);

        long now = System.currentTimeMillis();
        JwtPayload payload = new JwtPayload("jti-old", "johndoe", "fam-1", new Date(now), now, new Date(now + 60_000L));
        when(jwtUtils.parseToken("revoked.session.token")).thenReturn(payload);
        when(tokenBlacklistService.isTokenBlacklisted("jti-old")).thenReturn(false);
        when(tokenBlacklistService.isFamilyRevoked("fam-1")).thenReturn(false);
        when(tokenBlacklistService.isIssuedBeforeRevocation("johndoe", now)).thenReturn(true);

        filter.doFilter(request, response, filterChain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(filterChain, times(1)).doFilter(request, response);
    }

    @Test
    @DisplayName("doFilter - When token belongs to a revoked family, rejects authentication")
    void doFilter_RevokedFamily_DoesNotSetSecurityContext() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer revoked.family.token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain filterChain = mock(MockFilterChain.class);

        long now = System.currentTimeMillis();
        JwtPayload payload = new JwtPayload("jti-fam", "johndoe", "fam-revoked", new Date(now), now, new Date(now + 60_000L));
        when(jwtUtils.parseToken("revoked.family.token")).thenReturn(payload);
        when(tokenBlacklistService.isTokenBlacklisted("jti-fam")).thenReturn(false);
        when(tokenBlacklistService.isFamilyRevoked("fam-revoked")).thenReturn(true);

        filter.doFilter(request, response, filterChain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(filterChain, times(1)).doFilter(request, response);
    }

    @Test
    @DisplayName("doFilter - When downstream filter throws on blacklisted token, calls doFilter only once and propagates")
    void doFilter_BlacklistedTokenAndDownstreamThrows_CallsDoFilterOnceAndPropagates() throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer blacklisted.jwt.token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain filterChain = mock(MockFilterChain.class);

        long now = System.currentTimeMillis();
        JwtPayload payload = new JwtPayload("jti-revoked", "johndoe", "fam-1", new Date(now), now, new Date(now + 60_000L));
        when(jwtUtils.parseToken("blacklisted.jwt.token")).thenReturn(payload);
        when(tokenBlacklistService.isTokenBlacklisted("jti-revoked")).thenReturn(true);
        doThrow(new ServletException("Downstream error")).when(filterChain).doFilter(request, response);

        assertThrows(ServletException.class, () -> filter.doFilter(request, response, filterChain));

        verify(filterChain, times(1)).doFilter(request, response);
    }
}
