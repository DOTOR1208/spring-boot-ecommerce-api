package com.ecommerce.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;

import com.ecommerce.model.RefreshToken;
import com.ecommerce.model.User;

@DataJpaTest
class RefreshTokenRepositoryTest {

    @Autowired
    private TestEntityManager entityManager;

    @Autowired
    private RefreshTokenRepository refreshTokenRepository;

    private User user;

    @BeforeEach
    void setUp() {
        this.user = User.builder()
                .name("Test User")
                .userName("rt_user")
                .email("rt_user@example.com")
                .password("encoded_pass")
                .deleted(false)
                .build();
        entityManager.persistAndFlush(this.user);
    }

    @Test
    @DisplayName("findByTokenHash - Returns matching RefreshToken when hash exists")
    void findByTokenHash_ReturnsToken() {
        RefreshToken token = RefreshToken.builder()
                .tokenHash("hash_abc_123")
                .familyId("fam-1")
                .user(this.user)
                .expiryDate(Instant.now().plusSeconds(3600))
                .revoked(false)
                .createdAt(Instant.now())
                .build();
        entityManager.persistAndFlush(token);

        Optional<RefreshToken> found = refreshTokenRepository.findByTokenHash("hash_abc_123");

        assertThat(found).isPresent();
        assertThat(found.get().getUser().getUserName()).isEqualTo("rt_user");
    }

    @Test
    @DisplayName("revokeAllActiveByUser - Marks all active tokens for user as revoked")
    void revokeAllActiveByUser_RevokesActiveTokensOnly() {
        RefreshToken active1 = RefreshToken.builder()
                .tokenHash("hash_1")
                .familyId("fam-1")
                .user(this.user)
                .expiryDate(Instant.now().plusSeconds(3600))
                .revoked(false)
                .createdAt(Instant.now())
                .build();
        RefreshToken active2 = RefreshToken.builder()
                .tokenHash("hash_2")
                .familyId("fam-2")
                .user(this.user)
                .expiryDate(Instant.now().plusSeconds(3600))
                .revoked(false)
                .createdAt(Instant.now())
                .build();
        entityManager.persist(active1);
        entityManager.persist(active2);
        entityManager.flush();

        int updated = refreshTokenRepository.revokeAllActiveByUser(this.user);
        entityManager.clear();

        assertThat(updated).isEqualTo(2);
        assertThat(refreshTokenRepository.findByTokenHash("hash_1")).get().extracting(RefreshToken::isRevoked).isEqualTo(true);
        assertThat(refreshTokenRepository.findByTokenHash("hash_2")).get().extracting(RefreshToken::isRevoked).isEqualTo(true);
    }

    @Test
    @DisplayName("revokeAllByFamilyId - Marks only tokens in target family as revoked")
    void revokeAllByFamilyId_RevokesTargetFamilyOnly() {
        RefreshToken fam1Token = RefreshToken.builder()
                .tokenHash("hash_f1")
                .familyId("fam-target")
                .user(this.user)
                .expiryDate(Instant.now().plusSeconds(3600))
                .revoked(false)
                .createdAt(Instant.now())
                .build();
        RefreshToken fam2Token = RefreshToken.builder()
                .tokenHash("hash_f2")
                .familyId("fam-other")
                .user(this.user)
                .expiryDate(Instant.now().plusSeconds(3600))
                .revoked(false)
                .createdAt(Instant.now())
                .build();
        entityManager.persist(fam1Token);
        entityManager.persist(fam2Token);
        entityManager.flush();

        int updated = refreshTokenRepository.revokeAllByFamilyId("fam-target");
        entityManager.clear();

        assertThat(updated).isEqualTo(1);
        assertThat(refreshTokenRepository.findByTokenHash("hash_f1")).get().extracting(RefreshToken::isRevoked).isEqualTo(true);
        assertThat(refreshTokenRepository.findByTokenHash("hash_f2")).get().extracting(RefreshToken::isRevoked).isEqualTo(false);
    }
}
