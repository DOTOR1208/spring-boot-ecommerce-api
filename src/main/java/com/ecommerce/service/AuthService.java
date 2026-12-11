package com.ecommerce.service;

import com.ecommerce.dto.request.LogoutRequest;
import com.ecommerce.dto.request.RefreshTokenRequest;
import com.ecommerce.dto.request.SignInRequest;
import com.ecommerce.dto.request.SignUpRequest;
import com.ecommerce.dto.response.SignInResponse;
import com.ecommerce.dto.response.UserResponseDto;

public interface AuthService {

    SignInResponse signIn(SignInRequest request);

    SignInResponse refreshToken(RefreshTokenRequest request);

    UserResponseDto signUp(SignUpRequest request);

    void logout(LogoutRequest request);

    void logoutAll(String username);
}
