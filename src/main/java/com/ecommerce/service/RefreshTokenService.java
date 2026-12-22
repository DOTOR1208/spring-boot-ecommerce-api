package com.ecommerce.service;

import java.util.Date;

import com.ecommerce.model.User;

public interface RefreshTokenService {

    record IssuedRefreshToken(String rawToken, Date expiryDate, String familyId, long tokenVersion) {
    }

    record RotatedSession(User user, String familyId) {
    }

    IssuedRefreshToken createInitialSession(String username, String authenticatedPasswordHash);

    IssuedRefreshToken createRefreshToken(User user);

    IssuedRefreshToken createRefreshToken(User user, String familyId);

    RotatedSession verifyAndRotate(String rawToken);

    void revokeSessionByRefreshToken(String rawRefreshToken);

    void revokeFamilyById(String familyId);

    void revokeAllUserRefreshTokens(User user);
}
