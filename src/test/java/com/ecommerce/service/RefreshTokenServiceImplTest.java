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
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.test.util.ReflectionTestUtils;

import com.ecommerce.exception.BadRequestException;
import com.ecommerce.model.RefreshToken;
import com.ecommerce.model.TokenFamily;
import com.ecommerce.model.User;
import com.ecommerce.repository.AuthProjectionStateRepository;
import com.ecommerce.repository.RefreshTokenRepository;
import com.ecommerce.repository.RefreshTokenRepository.TokenLookupProjection;
import com.ecommerce.repository.TokenFamilyRepository;
import com.ecommerce.repository.UserRepository;
import com.ecommerce.service.RefreshTokenService.IssuedRefreshToken;
import com.ecommerce.service.RefreshTokenService.RotatedSession;
import com.ecommerce.service.impl.RefreshTokenServiceImpl;

@ExtendWith(MockitoExtension.class)
class RefreshTokenServiceImplTest {

    @Mock
    private AuthProjectionStateRepository authProjectionStateRepository;

    @Mock
    private RefreshTokenRepository refreshTokenRepository;

    @Mock
    private TokenFamilyRepository tokenFamilyRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private AuthRevocationOutboxService authRevocationOutboxService;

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
                .password("encoded_hash_v1")
                .deleted(false)
                .build();
    }

    @Test
    @DisplayName("createInitialSession - Issues token family and refresh token when user active and password hash matches")
    void createInitialSession_ActiveUserAndMatchingHash_CreatesSession() {
        when(userRepository.findByUserNameForShare("alice")).thenReturn(Optional.of(sampleUser));

        IssuedRefreshToken issued = refreshTokenService.createInitialSession("alice", "encoded_hash_v1");

        assertNotNull(issued.rawToken());
        verify(tokenFamilyRepository).save(any(TokenFamily.class));
        verify(refreshTokenRepository).save(any(RefreshToken.class));
    }

    @Test
    @DisplayName("createInitialSession - Rejects with DisabledException when user was soft-deleted concurrently")
    void createInitialSession_DeletedUser_ThrowsDisabledException() {
        sampleUser.setDeleted(true);
        when(userRepository.findByUserNameForShare("alice")).thenReturn(Optional.of(sampleUser));

        assertThrows(DisabledException.class,
                () -> refreshTokenService.createInitialSession("alice", "encoded_hash_v1"));
        verify(tokenFamilyRepository, never()).save(any());
        verify(refreshTokenRepository, never()).save(any());
    }

    @Test
    @DisplayName("createInitialSession - Rejects with BadCredentialsException when password hash changed concurrently")
    void createInitialSession_StalePasswordHash_ThrowsBadCredentialsException() {
        sampleUser.setPassword("encoded_hash_v2");
        when(userRepository.findByUserNameForShare("alice")).thenReturn(Optional.of(sampleUser));

        assertThrows(BadCredentialsException.class,
                () -> refreshTokenService.createInitialSession("alice", "encoded_hash_v1"));
        verify(tokenFamilyRepository, never()).save(any());
        verify(refreshTokenRepository, never()).save(any());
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
    @DisplayName("verifyAndRotate - Locks User (S) and TokenFamily (X), consumes active token and returns RotatedSession")
    void verifyAndRotate_ValidToken_RotatesAndReturnsUser() {
        TokenLookupProjection meta = new TokenLookupProjection(1, "fam-1", Instant.now().plusSeconds(3600));
        TokenFamily activeFamily = TokenFamily.builder()
                .familyId("fam-1")
                .user(sampleUser)
                .revoked(false)
                .createdAt(Instant.now())
                .build();

        when(refreshTokenRepository.findMetadataByTokenHash(any())).thenReturn(Optional.of(meta));
        when(userRepository.findByIdForShare(1)).thenReturn(Optional.of(sampleUser));
        when(tokenFamilyRepository.findByFamilyIdForUpdate("fam-1")).thenReturn(Optional.of(activeFamily));
        when(refreshTokenRepository.consumeActiveToken(any(), any())).thenReturn(1);

        RotatedSession result = refreshTokenService.verifyAndRotate("raw-token-value");

        assertEquals("alice", result.user().getUserName());
        assertEquals("fam-1", result.familyId());
        verify(userRepository).findByIdForShare(1);
        verify(tokenFamilyRepository).findByFamilyIdForUpdate("fam-1");
        verify(refreshTokenRepository).consumeActiveToken(any(), any());
    }

    @Test
    @DisplayName("verifyAndRotate - Rejects rotation when locked User is soft-deleted")
    void verifyAndRotate_DeletedUser_ThrowsBadRequestWithoutConsumingToken() {
        sampleUser.setDeleted(true);
        TokenLookupProjection meta = new TokenLookupProjection(1, "fam-1", Instant.now().plusSeconds(3600));

        when(refreshTokenRepository.findMetadataByTokenHash(any())).thenReturn(Optional.of(meta));
        when(userRepository.findByIdForShare(1)).thenReturn(Optional.of(sampleUser));

        assertThrows(BadRequestException.class, () -> refreshTokenService.verifyAndRotate("raw-token-value"));
        verify(refreshTokenRepository, never()).consumeActiveToken(any(), any());
    }

    @Test
    @DisplayName("verifyAndRotate - Revokes entire token family in MySQL and Redis when revoked token is reused")
    void verifyAndRotate_RevokedToken_RevokesEntireFamilyAndThrowsBadRequest() {
        TokenLookupProjection meta = new TokenLookupProjection(1, "fam-compromised", Instant.now().plusSeconds(3600));
        TokenFamily activeFamily = TokenFamily.builder()
                .familyId("fam-compromised")
                .user(sampleUser)
                .revoked(false)
                .createdAt(Instant.now())
                .build();
        RefreshToken revokedToken = RefreshToken.builder()
                .id(10L)
                .tokenHash("any")
                .familyId("fam-compromised")
                .user(sampleUser)
                .expiryDate(Instant.now().plusSeconds(3600))
                .revoked(true)
                .createdAt(Instant.now())
                .build();

        when(refreshTokenRepository.findMetadataByTokenHash(any())).thenReturn(Optional.of(meta));
        when(userRepository.findByIdForShare(1)).thenReturn(Optional.of(sampleUser));
        when(tokenFamilyRepository.findByFamilyIdForUpdate("fam-compromised")).thenReturn(Optional.of(activeFamily));
        when(refreshTokenRepository.consumeActiveToken(any(), any())).thenReturn(0);
        when(refreshTokenRepository.findByTokenHashForShare(any())).thenReturn(Optional.of(revokedToken));
        when(refreshTokenRepository.revokeAllByFamilyId("fam-compromised")).thenReturn(1);

        assertThrows(BadRequestException.class, () -> refreshTokenService.verifyAndRotate("raw-token-value"));
        assertTrue(activeFamily.isRevoked());
        assertNotNull(activeFamily.getRevokedAt());
        verify(tokenFamilyRepository).save(activeFamily);
        verify(refreshTokenRepository).revokeAllByFamilyId("fam-compromised");
        verify(authRevocationOutboxService).enqueueFamilyRevocation(
                org.mockito.ArgumentMatchers.eq("fam-compromised"), any(Instant.class));
    }

    @Test
    @DisplayName("verifyAndRotate - Rejects immediately when TokenFamily row is missing (fail-closed)")
    void verifyAndRotate_MissingFamily_ThrowsBadRequestWithoutConsumingToken() {
        TokenLookupProjection meta = new TokenLookupProjection(1, "fam-missing", Instant.now().plusSeconds(3600));

        when(refreshTokenRepository.findMetadataByTokenHash(any())).thenReturn(Optional.of(meta));
        when(userRepository.findByIdForShare(1)).thenReturn(Optional.of(sampleUser));
        when(tokenFamilyRepository.findByFamilyIdForUpdate("fam-missing")).thenReturn(Optional.empty());

        assertThrows(BadRequestException.class, () -> refreshTokenService.verifyAndRotate("raw-token-value"));
        verify(refreshTokenRepository, never()).consumeActiveToken(any(), any());
        verify(authRevocationOutboxService, never()).enqueueFamilyRevocation(any(), any());
    }

    @Test
    @DisplayName("revokeFamilyById - Skips redundant DB/Redis revocation when family is already revoked")
    void revokeFamilyById_AlreadyRevoked_SkipsRedundantRedisRevocation() {
        TokenFamily revokedFamily = TokenFamily.builder()
                .familyId("fam-compromised")
                .user(sampleUser)
                .revoked(true)
                .revokedAt(Instant.now().minusSeconds(10))
                .createdAt(Instant.now().minusSeconds(60))
                .build();

        when(tokenFamilyRepository.findByFamilyIdForUpdate("fam-compromised")).thenReturn(Optional.of(revokedFamily));

        refreshTokenService.revokeFamilyById("fam-compromised");

        verify(tokenFamilyRepository, never()).save(any());
        verify(refreshTokenRepository, never()).revokeAllByFamilyId(any());
        verify(authRevocationOutboxService, never()).enqueueFamilyRevocation(any(), any());
    }

    @Test
    @DisplayName("verifyAndRotate - Throws BadRequestException when token is expired")
    void verifyAndRotate_ExpiredToken_ThrowsBadRequest() {
        Instant expiredAt = Instant.now().minusSeconds(60);
        TokenLookupProjection meta = new TokenLookupProjection(1, "fam-expired", expiredAt);
        TokenFamily activeFamily = TokenFamily.builder()
                .familyId("fam-expired")
                .user(sampleUser)
                .revoked(false)
                .createdAt(Instant.now().minusSeconds(120))
                .build();
        RefreshToken expiredToken = RefreshToken.builder()
                .id(10L)
                .tokenHash("any")
                .user(sampleUser)
                .expiryDate(expiredAt)
                .revoked(false)
                .createdAt(Instant.now().minusSeconds(120))
                .build();

        when(refreshTokenRepository.findMetadataByTokenHash(any())).thenReturn(Optional.of(meta));
        when(userRepository.findByIdForShare(1)).thenReturn(Optional.of(sampleUser));
        when(tokenFamilyRepository.findByFamilyIdForUpdate("fam-expired")).thenReturn(Optional.of(activeFamily));
        when(refreshTokenRepository.consumeActiveToken(any(), any())).thenReturn(0);
        when(refreshTokenRepository.findByTokenHashForShare(any())).thenReturn(Optional.of(expiredToken));

        assertThrows(BadRequestException.class, () -> refreshTokenService.verifyAndRotate("raw-token-value"));
    }

    @Test
    @DisplayName("verifyAndRotate - Rejects immediately without consuming token when TokenFamily is already revoked")
    void verifyAndRotate_RevokedFamily_ThrowsBadRequestWithoutConsumingToken() {
        TokenLookupProjection meta = new TokenLookupProjection(1, "fam-logged-out", Instant.now().plusSeconds(3600));
        TokenFamily revokedFamily = TokenFamily.builder()
                .familyId("fam-logged-out")
                .user(sampleUser)
                .revoked(true)
                .createdAt(Instant.now())
                .build();

        when(refreshTokenRepository.findMetadataByTokenHash(any())).thenReturn(Optional.of(meta));
        when(userRepository.findByIdForShare(1)).thenReturn(Optional.of(sampleUser));
        when(tokenFamilyRepository.findByFamilyIdForUpdate("fam-logged-out")).thenReturn(Optional.of(revokedFamily));

        assertThrows(BadRequestException.class, () -> refreshTokenService.verifyAndRotate("raw-token-value"));
        verify(refreshTokenRepository, never()).consumeActiveToken(any(), any());
        verify(authRevocationOutboxService, never()).enqueueFamilyRevocation(any(), any());
    }

    @Test
    @DisplayName("revokeAllUserRefreshTokens - Locks active families in deterministic order and revokes tokens")
    void revokeAllUserRefreshTokens_DelegatesToRepository() {
        TokenFamily famA = TokenFamily.builder().familyId("fam-a").user(sampleUser).revoked(false).build();
        TokenFamily famB = TokenFamily.builder().familyId("fam-b").user(sampleUser).revoked(false).build();
        when(tokenFamilyRepository.findAllActiveByUserForUpdate(sampleUser)).thenReturn(List.of(famA, famB));
        when(refreshTokenRepository.revokeAllActiveByUser(sampleUser)).thenReturn(2);

        refreshTokenService.revokeAllUserRefreshTokens(sampleUser);

        assertTrue(famA.isRevoked());
        assertTrue(famB.isRevoked());
        verify(tokenFamilyRepository).saveAllAndFlush(List.of(famA, famB));
        verify(refreshTokenRepository).revokeAllActiveByUser(sampleUser);
    }

    @Test
    @DisplayName("revokeSessionByRefreshToken - Locks TokenFamily, revokes family in MySQL and Redis")
    void revokeSessionByRefreshToken_ValidToken_RevokesFamily() {
        TokenLookupProjection meta = new TokenLookupProjection(1, "fam-logout", Instant.now().plusSeconds(3600));
        TokenFamily activeFamily = TokenFamily.builder()
                .familyId("fam-logout")
                .user(sampleUser)
                .revoked(false)
                .createdAt(Instant.now())
                .build();

        when(refreshTokenRepository.findMetadataByTokenHash(any())).thenReturn(Optional.of(meta));
        when(tokenFamilyRepository.findByFamilyIdForUpdate("fam-logout")).thenReturn(Optional.of(activeFamily));
        when(refreshTokenRepository.revokeAllByFamilyId("fam-logout")).thenReturn(1);

        refreshTokenService.revokeSessionByRefreshToken("raw-refresh-token");

        assertTrue(activeFamily.isRevoked());
        verify(tokenFamilyRepository).save(activeFamily);
        verify(refreshTokenRepository).revokeAllByFamilyId("fam-logout");
        verify(authRevocationOutboxService).enqueueFamilyRevocation(
                org.mockito.ArgumentMatchers.eq("fam-logout"), any(Instant.class));
    }

    @Test
    @DisplayName("revokeSessionByRefreshToken - Is idempotent and skips Outbox/audit when TokenFamily already revoked")
    void revokeSessionByRefreshToken_AlreadyRevoked_DoesNotReRevoke() {
        TokenLookupProjection meta = new TokenLookupProjection(1, "fam-logout", Instant.now().plusSeconds(3600));
        TokenFamily revokedFamily = TokenFamily.builder()
                .familyId("fam-logout")
                .user(sampleUser)
                .revoked(true)
                .createdAt(Instant.now())
                .build();

        when(refreshTokenRepository.findMetadataByTokenHash(any())).thenReturn(Optional.of(meta));
        when(tokenFamilyRepository.findByFamilyIdForUpdate("fam-logout")).thenReturn(Optional.of(revokedFamily));

        refreshTokenService.revokeSessionByRefreshToken("raw-refresh-token");

        verify(tokenFamilyRepository, never()).save(any());
        verify(refreshTokenRepository, never()).revokeAllByFamilyId(any());
        verify(authRevocationOutboxService, never()).enqueueFamilyRevocation(any(), any());
    }
}
