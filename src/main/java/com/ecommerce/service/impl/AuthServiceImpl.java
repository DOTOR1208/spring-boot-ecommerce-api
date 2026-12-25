package com.ecommerce.service.impl;

import java.time.Instant;
import java.util.Date;
import java.util.List;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import com.ecommerce.constant.SecurityRole;
import com.ecommerce.dto.request.LogoutRequest;
import com.ecommerce.dto.request.RefreshTokenRequest;
import com.ecommerce.dto.request.SignInRequest;
import com.ecommerce.dto.request.SignUpRequest;
import com.ecommerce.dto.response.SignInResponse;
import com.ecommerce.dto.response.UserResponseDto;
import com.ecommerce.exception.BadRequestException;
import com.ecommerce.exception.UserAlreadyExistException;
import com.ecommerce.exception.UserNotFoundException;
import com.ecommerce.mapper.UserMapper;
import com.ecommerce.model.Cart;
import com.ecommerce.model.Role;
import com.ecommerce.model.User;
import com.ecommerce.repository.AuthProjectionStateRepository;
import com.ecommerce.repository.RoleRepository;
import com.ecommerce.repository.UserRepository;
import com.ecommerce.security.CustomUserDetails;
import com.ecommerce.service.AuthRevocationOutboxService;
import com.ecommerce.service.AuthService;
import com.ecommerce.service.RefreshTokenService;
import com.ecommerce.service.RefreshTokenService.IssuedRefreshToken;
import com.ecommerce.service.RefreshTokenService.RotatedSession;
import com.ecommerce.utils.DatabaseConstraintUtils;
import com.ecommerce.utils.JwtUtils;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class AuthServiceImpl implements AuthService {

    private final AuthenticationManager authenticationManager;
    private final AuthProjectionStateRepository authProjectionStateRepository;
    private final UserRepository userRepository;
    private final RoleRepository roleRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtUtils jwtUtils;
    private final UserMapper userMapper;
    private final AuthRevocationOutboxService authRevocationOutboxService;
    private final RefreshTokenService refreshTokenService;

    @Override
    public SignInResponse signIn(final SignInRequest request) {
        log.info("Authenticating user with username: {}", request.getUserName());

        Authentication authentication = this.authenticationManager.authenticate(
                new UsernamePasswordAuthenticationToken(request.getUserName(), request.getPassword())
        );

        CustomUserDetails userDetails = (CustomUserDetails) authentication.getPrincipal();
        IssuedRefreshToken refreshToken = this.refreshTokenService.createInitialSession(
                userDetails.getUsername(),
                userDetails.getPassword()
        );
        String token = this.jwtUtils.generateToken(userDetails, refreshToken.familyId(), refreshToken.tokenVersion());
        Date expiredDate = this.jwtUtils.extractExpiration(token);

        log.info("User '{}' authenticated successfully", request.getUserName());

        return SignInResponse.builder()
                .token(token)
                .expiredDate(expiredDate)
                .refreshToken(refreshToken.rawToken())
                .refreshExpiredDate(refreshToken.expiryDate())
                .build();
    }

    @Override
    @Transactional(noRollbackFor = BadRequestException.class)
    public SignInResponse refreshToken(final RefreshTokenRequest request) {
        RotatedSession session = this.refreshTokenService.verifyAndRotate(request.getRefreshToken());
        User user = session.user();

        if (user.isDeleted()) {
            throw new BadRequestException("User account is disabled");
        }

        CustomUserDetails userDetails = new CustomUserDetails(user);
        String newAccessToken = this.jwtUtils.generateToken(userDetails, session.familyId());
        Date expiredDate = this.jwtUtils.extractExpiration(newAccessToken);
        IssuedRefreshToken newRefreshToken = this.refreshTokenService.createRefreshToken(user, session.familyId());

        log.info("Rotated refresh token and issued new access token for user '{}'", user.getUserName());

        return SignInResponse.builder()
                .token(newAccessToken)
                .expiredDate(expiredDate)
                .refreshToken(newRefreshToken.rawToken())
                .refreshExpiredDate(newRefreshToken.expiryDate())
                .build();
    }

    @Override
    @Transactional
    public UserResponseDto signUp(final SignUpRequest request) {
        log.info("Processing sign-up request for username: {}, email: {}", request.getUserName(), request.getEmail());

        if (this.userRepository.existsByUserName(request.getUserName())) {
            log.warn("Sign-up failed: username '{}' already exists", request.getUserName());
            throw new UserAlreadyExistException(String.format("User with username '%s' already exists", request.getUserName()));
        }

        if (this.userRepository.existsByEmail(request.getEmail())) {
            log.warn("Sign-up failed: email '{}' already exists", request.getEmail());
            throw new UserAlreadyExistException(String.format("User with email '%s' already exists", request.getEmail()));
        }

        User user = this.userMapper.toModel(request);
        user.setPassword(this.passwordEncoder.encode(request.getPassword()));
        user.setDeleted(false);

        List<Role> roles = this.roleRepository.findByName(SecurityRole.ROLE_USER);
        if (roles.isEmpty()) {
            roles = this.roleRepository.findByName("ROLE_" + SecurityRole.ROLE_USER);
        }
        user.setRoles(roles);

        Cart cart = Cart.builder()
                .user(user)
                .build();
        user.setCart(cart);

        User savedUser;
        try {
            savedUser = this.userRepository.saveAndFlush(user);
        } catch (DataIntegrityViolationException ex) {
            if (DatabaseConstraintUtils.isUniqueConstraintViolation(ex)) {
                log.warn("Concurrent sign-up conflict for username '{}' or email '{}'",
                        request.getUserName(), request.getEmail());
                throw new UserAlreadyExistException("Username or email already exists");
            }
            throw ex;
        }
        log.info("User registered successfully with ID: {}", savedUser.getId());

        return this.userMapper.toDTO(savedUser);
    }

    @Override
    @Transactional
    public void logout(final LogoutRequest request) {
        this.refreshTokenService.revokeSessionByRefreshToken(request.getRefreshToken());
    }

    @Override
    @Transactional
    public void logoutAll(final String username) {
        // Lock ordering contract: ProjectionState (S) -> User (X) -> TokenFamily (X, ASC) -> RefreshToken
        this.authProjectionStateRepository.findSingletonForShare();
        User user = this.userRepository.findByUserNameForUpdate(username)
                .filter(u -> !u.isDeleted())
                .orElseThrow(() -> new UserNotFoundException(
                        String.format("User not found with username: %s", username)));

        final Integer userId = user.getId();
        final long newVersion = user.incrementTokenVersion();
        final Instant updatedAt = user.getTokenVersionUpdatedAt();
        this.userRepository.saveAndFlush(user);
        this.refreshTokenService.revokeAllUserRefreshTokens(user);
        this.authRevocationOutboxService.enqueueUserMinTokenVersion(userId, newVersion, updatedAt);
        log.info("Revoked all active sessions and enqueued outbox event for userId={} (tokenVersion={})", userId, newVersion);
    }
}
