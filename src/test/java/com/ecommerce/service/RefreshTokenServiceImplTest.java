package com.ecommerce.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import com.ecommerce.exception.BadRequestException;
import com.ecommerce.model.RefreshToken;
import com.ecommerce.model.TokenFamily;
import com.ecommerce.model.User;
import com.ecommerce.repository.RefreshTokenRepository;
import com.ecommerce.repository.TokenFamilyRepository;
import com.ecommerce.service.RefreshTokenService.IssuedRefreshToken;
import com.ecommerce.service.RefreshTokenService.RotatedSession;
import com.ecommerce.service.impl.RefreshTokenServiceImpl;

@ExtendWith(MockitoExtension.class)
class RefreshTokenServiceImplTest {

    @Mock
    private RefreshTokenRepository refreshTokenRepository;

    @Mock
    private TokenFamilyRepository tokenFamilyRepository;

    @Mock
    private TokenBlacklistService tokenBlacklistService;

    @InjectMocks
    private RefreshTokenServiceImpl refreshTokenService;

    private User sampleUser;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(this.refreshTokenService, "refreshDurationSeconds", 604800L);
        this.sampleUser = User.builder()
                .id(1)
                .userName("alice")
                .email("alice@example.com")
                .deleted(false)
                .build();
    }

    @Test
    @DisplayName("createRefreshToken - Stores SHA-256 hash instead of raw token and returns raw token")
    void createRefreshToken_StoresHashAndReturnsRawToken() {
        IssuedRefreshToken issued = refreshTokenService.createRefreshToken(sampleUser);

        ArgumentCaptor<RefreshToken> captor = ArgumentCaptor.forClass(RefreshToken.class);
        verify(refreshTokenRepository).save(captor.capture());
        verify(tokenFamilyRepository).save(any(TokenFamily.class));

        RefreshToken saved = captor.getValue();
        assertNotNull(issued.rawToken());
        assertNotNull(issued.expiryDate());
        assertNotEquals(issued.rawToken(), saved.getTokenHash());
        assertEquals(64, saved.getTokenHash().length());
        assertFalse(saved.isRevoked());
    }

    @Test
    @DisplayName("verifyAndRotate - Atomically consumes active token and returns RotatedSession")
    void verifyAndRotate_ValidToken_RotatesAndReturnsUser() {
        RefreshToken existing = RefreshToken.builder()
                .id(10L)
                .tokenHash("any")
                .familyId("fam-1")
                .user(sampleUser)
                .expiryDate(Instant.now().plusSeconds(3600))
                .revoked(true)
                .createdAt(Instant.now())
                .build();

        when(refreshTokenRepository.consumeActiveToken(any(), any())).thenReturn(1);
        when(refreshTokenRepository.findByTokenHashWithUser(any())).thenReturn(Optional.of(existing));

        RotatedSession result = refreshTokenService.verifyAndRotate("raw-token-value");

        assertEquals("alice", result.user().getUserName());
        assertEquals("fam-1", result.familyId());
        verify(refreshTokenRepository).consumeActiveToken(any(), any());
    }

    @Test
    @DisplayName("verifyAndRotate - Revokes entire token family in MySQL and Redis when revoked token is reused")
    void verifyAndRotate_RevokedToken_RevokesEntireFamilyAndThrowsBadRequest() {
        RefreshToken revokedToken = RefreshToken.builder()
                .id(10L)
                .tokenHash("any")
                .familyId("fam-compromised")
                .user(sampleUser)
                .expiryDate(Instant.now().plusSeconds(3600))
                .revoked(true)
                .createdAt(Instant.now())
                .build();

        when(refreshTokenRepository.consumeActiveToken(any(), any())).thenReturn(0);
        when(refreshTokenRepository.findByTokenHashWithUser(any())).thenReturn(Optional.of(revokedToken));
        when(refreshTokenRepository.revokeAllByFamilyId("fam-compromised")).thenReturn(1);

        assertThrows(BadRequestException.class, () -> refreshTokenService.verifyAndRotate("raw-token-value"));
        verify(refreshTokenRepository).revokeAllByFamilyId("fam-compromised");
        verify(tokenBlacklistService).revokeFamily("fam-compromised");
    }

    @Test
    @DisplayName("verifyAndRotate - Skips redundant Redis revocation when family already has no active tokens")
    void verifyAndRotate_DuplicateReuse_SkipsRedundantRedisRevocation() {
        RefreshToken revokedToken = RefreshToken.builder()
                .id(10L)
                .tokenHash("any")
                .familyId("fam-compromised")
                .user(sampleUser)
                .expiryDate(Instant.now().plusSeconds(3600))
                .revoked(true)
                .createdAt(Instant.now())
                .build();

        when(refreshTokenRepository.consumeActiveToken(any(), any())).thenReturn(0);
        when(refreshTokenRepository.findByTokenHashWithUser(any())).thenReturn(Optional.of(revokedToken));
        when(refreshTokenRepository.revokeAllByFamilyId("fam-compromised")).thenReturn(0);

        assertThrows(BadRequestException.class, () -> refreshTokenService.verifyAndRotate("raw-token-value"));
        verify(refreshTokenRepository).revokeAllByFamilyId("fam-compromised");
        verify(tokenBlacklistService, never()).revokeFamily(any());
    }

    @Test
    @DisplayName("verifyAndRotate - Throws BadRequestException when token is expired")
    void verifyAndRotate_ExpiredToken_ThrowsBadRequest() {
        RefreshToken expiredToken = RefreshToken.builder()
                .id(10L)
                .tokenHash("any")
                .user(sampleUser)
                .expiryDate(Instant.now().minusSeconds(60))
                .revoked(false)
                .createdAt(Instant.now().minusSeconds(120))
                .build();

        when(refreshTokenRepository.consumeActiveToken(any(), any())).thenReturn(0);
        when(refreshTokenRepository.findByTokenHashWithUser(any())).thenReturn(Optional.of(expiredToken));

        assertThrows(BadRequestException.class, () -> refreshTokenService.verifyAndRotate("raw-token-value"));
    }

    @Test
    @DisplayName("verifyAndRotate - Rejects immediately without consuming token when TokenFamily is already revoked")
    void verifyAndRotate_RevokedFamily_ThrowsBadRequestWithoutConsumingToken() {
        RefreshToken existing = RefreshToken.builder()
                .id(10L)
                .tokenHash("any")
                .familyId("fam-logged-out")
                .user(sampleUser)
                .expiryDate(Instant.now().plusSeconds(3600))
                .revoked(false)
                .createdAt(Instant.now())
                .build();
        TokenFamily revokedFamily = TokenFamily.builder()
                .familyId("fam-logged-out")
                .user(sampleUser)
                .revoked(true)
                .createdAt(Instant.now())
                .build();

        when(refreshTokenRepository.findByTokenHashWithUser(any())).thenReturn(Optional.of(existing));
        when(tokenFamilyRepository.findByFamilyIdForUpdate("fam-logged-out")).thenReturn(Optional.of(revokedFamily));

        assertThrows(BadRequestException.class, () -> refreshTokenService.verifyAndRotate("raw-token-value"));
        verify(refreshTokenRepository, never()).consumeActiveToken(any(), any());
        verify(tokenBlacklistService, never()).revokeFamily(any());
    }

    @Test
    @DisplayName("revokeAllUserRefreshTokens - Delegates bulk revocation to family and token repositories")
    void revokeAllUserRefreshTokens_DelegatesToRepository() {
        when(tokenFamilyRepository.revokeAllActiveByUser(sampleUser)).thenReturn(1);
        when(refreshTokenRepository.revokeAllActiveByUser(sampleUser)).thenReturn(2);

        refreshTokenService.revokeAllUserRefreshTokens(sampleUser);

        verify(tokenFamilyRepository).revokeAllActiveByUser(sampleUser);
        verify(refreshTokenRepository).revokeAllActiveByUser(sampleUser);
    }

    @Test
    @DisplayName("revokeSessionByRefreshToken - Locks TokenFamily, revokes family in MySQL and Redis")
    void revokeSessionByRefreshToken_ValidToken_RevokesFamily() {
        RefreshToken existing = RefreshToken.builder()
                .id(10L)
                .tokenHash("any")
                .familyId("fam-logout")
                .user(sampleUser)
                .expiryDate(Instant.now().plusSeconds(3600))
                .revoked(false)
                .createdAt(Instant.now())
                .build();
        TokenFamily activeFamily = TokenFamily.builder()
                .familyId("fam-logout")
                .user(sampleUser)
                .revoked(false)
                .createdAt(Instant.now())
                .build();

        when(refreshTokenRepository.findByTokenHash(any())).thenReturn(Optional.of(existing));
        when(tokenFamilyRepository.findByFamilyIdForUpdate("fam-logout")).thenReturn(Optional.of(activeFamily));
        when(refreshTokenRepository.revokeAllByFamilyId("fam-logout")).thenReturn(1);

        refreshTokenService.revokeSessionByRefreshToken("raw-refresh-token");

        assertTrue(activeFamily.isRevoked());
        verify(tokenFamilyRepository).save(activeFamily);
        verify(refreshTokenRepository).revokeAllByFamilyId("fam-logout");
        verify(tokenBlacklistService).revokeFamily("fam-logout");
    }

    @Test
    @DisplayName("revokeSessionByRefreshToken - Is idempotent and skips Redis/audit when TokenFamily already revoked")
    void revokeSessionByRefreshToken_AlreadyRevoked_DoesNotReRevoke() {
        RefreshToken existing = RefreshToken.builder()
                .id(10L)
                .tokenHash("any")
                .familyId("fam-logout")
                .user(sampleUser)
                .expiryDate(Instant.now().plusSeconds(3600))
                .revoked(true)
                .createdAt(Instant.now())
                .build();
        TokenFamily revokedFamily = TokenFamily.builder()
                .familyId("fam-logout")
                .user(sampleUser)
                .revoked(true)
                .createdAt(Instant.now())
                .build();

        when(refreshTokenRepository.findByTokenHash(any())).thenReturn(Optional.of(existing));
        when(tokenFamilyRepository.findByFamilyIdForUpdate("fam-logout")).thenReturn(Optional.of(revokedFamily));

        refreshTokenService.revokeSessionByRefreshToken("raw-refresh-token");

        verify(tokenFamilyRepository, never()).save(any());
        verify(refreshTokenRepository, never()).revokeAllByFamilyId(any());
        verify(tokenBlacklistService, never()).revokeFamily(any());
    }
}
