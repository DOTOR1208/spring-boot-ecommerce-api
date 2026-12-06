package com.ecommerce.controller;

import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.ecommerce.dto.request.LogoutRequest;
import com.ecommerce.dto.request.RefreshTokenRequest;
import com.ecommerce.dto.request.SignInRequest;
import com.ecommerce.dto.request.SignUpRequest;
import com.ecommerce.dto.response.SignInResponse;
import com.ecommerce.dto.response.UserResponseDto;
import com.ecommerce.envelope.SuccessResponse;
import com.ecommerce.service.AuthService;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;

    @PostMapping("/signup")
    public SuccessResponse<UserResponseDto> signUp(@Valid @RequestBody final SignUpRequest request) {
        log.info("Received sign-up request for username: {}", request.getUserName());
        return SuccessResponse.of(this.authService.signUp(request));
    }

    @PostMapping("/signin")
    public SuccessResponse<SignInResponse> signIn(@Valid @RequestBody final SignInRequest request) {
        log.info("Received sign-in request for username: {}", request.getUserName());
        return SuccessResponse.of(this.authService.signIn(request));
    }

    @PostMapping("/refresh")
    public SuccessResponse<SignInResponse> refreshToken(@Valid @RequestBody final RefreshTokenRequest request) {
        log.info("Received refresh token request");
        return SuccessResponse.of(this.authService.refreshToken(request));
    }

    @PostMapping("/logout")
    public SuccessResponse<String> logout(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) final String authorizationHeader,
            @RequestBody(required = false) final LogoutRequest request) {
        log.info("Received logout request");
        this.authService.logout(authorizationHeader, request);
        return SuccessResponse.of("Logged out successfully");
    }
}
