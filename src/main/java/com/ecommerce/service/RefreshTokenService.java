package com.ecommerce.service;

import java.util.Date;

import com.ecommerce.model.User;

public interface RefreshTokenService {

    record IssuedRefreshToken(String rawToken, Date expiryDate) {
    }

    IssuedRefreshToken createRefreshToken(User user);

    User verifyAndRotate(String rawToken);

    void revokeToken(String rawToken);

    void revokeAllUserRefreshTokens(User user);
}
