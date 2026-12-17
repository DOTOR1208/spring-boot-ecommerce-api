package com.ecommerce.service.impl;

import java.util.List;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import com.ecommerce.dto.request.ChangePasswordRequest;
import com.ecommerce.dto.request.UserRequestDto;
import com.ecommerce.dto.response.UserResponseDto;
import com.ecommerce.exception.BadRequestException;
import com.ecommerce.exception.UserAlreadyExistException;
import com.ecommerce.exception.UserNotFoundException;
import com.ecommerce.mapper.UserMapper;
import com.ecommerce.model.User;
import com.ecommerce.repository.UserRepository;
import com.ecommerce.service.RefreshTokenService;
import com.ecommerce.service.TokenBlacklistService;
import com.ecommerce.service.UserService;
import com.ecommerce.utils.DatabaseConstraintUtils;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class UserServiceImpl implements UserService {

    private final UserRepository userRepository;
    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final RefreshTokenService refreshTokenService;
    private final TokenBlacklistService tokenBlacklistService;

    @Override
    @Transactional(readOnly = true)
    public List<UserResponseDto> getAllUsers() {
        log.info("Fetching all users");
        List<User> users = this.userRepository.findAll();
        return this.userMapper.toDTOs(users);
    }

    @Override
    @Transactional(readOnly = true)
    public Page<UserResponseDto> getAllUsers(final Pageable pageable) {
        log.info("Fetching users with pagination: {}", pageable);
        return this.userRepository.findAll(pageable)
                .map(this.userMapper::toDTO);
    }

    @Override
    @Transactional(readOnly = true)
    public UserResponseDto getUserById(final Integer id) {
        log.info("Fetching user by ID: {}", id);
        User user = this.userRepository.findById(id)
                .orElseThrow(() -> new UserNotFoundException(String.format("User not found with id: %d", id)));
        return this.userMapper.toDTO(user);
    }

    @Override
    @Transactional(readOnly = true)
    public UserResponseDto getUserByUsername(final String username) {
        log.info("Fetching user by username: {}", username);
        User user = this.userRepository.findByUserName(username)
                .filter(u -> !u.isDeleted())
                .orElseThrow(() -> new UserNotFoundException(String.format("User not found with username: %s", username)));
        return this.userMapper.toDTO(user);
    }

    @Override
    @Transactional(readOnly = true)
    public User getUserEntityByUsername(final String username) {
        log.info("Fetching user entity by username: {}", username);
        return this.userRepository.findByUserName(username)
                .filter(u -> !u.isDeleted())
                .orElseThrow(() -> new UserNotFoundException(String.format("User not found with username: %s", username)));
    }

    @Override
    @Transactional
    public UserResponseDto updateCurrentUser(final String username, final UserRequestDto request) {
        log.info("Updating current user profile for username: '{}'", username);
        User user = this.userRepository.findByUserNameForUpdate(username)
                .filter(u -> !u.isDeleted())
                .orElseThrow(() -> new UserNotFoundException(String.format("User not found with username: %s", username)));
        return applyUserUpdate(user, request);
    }

    @Override
    @Transactional
    public void changePassword(final String username, final ChangePasswordRequest request) {
        log.info("Processing change password request for user: '{}'", username);

        if (!request.getNewPassword().equals(request.getConfirmPassword())) {
            log.warn("Change password failed for user '{}': new password and confirmation do not match", username);
            throw new BadRequestException("New password and confirmation password do not match");
        }

        User user = this.userRepository.findByUserNameForUpdate(username)
                .filter(u -> !u.isDeleted())
                .orElseThrow(() -> new UserNotFoundException(String.format("User not found with username: %s", username)));

        if (!this.passwordEncoder.matches(request.getCurrentPassword(), user.getPassword())) {
            log.warn("Change password failed for user '{}': current password is incorrect", username);
            throw new BadRequestException("Current password is incorrect");
        }

        if (this.passwordEncoder.matches(request.getNewPassword(), user.getPassword())) {
            log.warn("Change password failed for user '{}': new password cannot be same as current password", username);
            throw new BadRequestException("New password cannot be the same as current password");
        }

        user.setPassword(this.passwordEncoder.encode(request.getNewPassword()));
        this.userRepository.save(user);
        this.refreshTokenService.revokeAllUserRefreshTokens(user);
        this.tokenBlacklistService.revokeAllUserAccessTokens(username);
        log.info("Password changed and all active sessions revoked for user: '{}'", username);
    }

    @Override
    @Transactional
    public UserResponseDto updateUser(final Integer id, final UserRequestDto request) {
        log.info("Updating user with ID: {}", id);

        User user = this.userRepository.findByIdForUpdate(id)
                .filter(u -> !u.isDeleted())
                .orElseThrow(() -> new UserNotFoundException(String.format("User not found with id: %d", id)));

        return applyUserUpdate(user, request);
    }

    private UserResponseDto applyUserUpdate(final User user, final UserRequestDto request) {
        if (!user.getUserName().equals(request.getUserName()) && this.userRepository.existsByUserName(request.getUserName())) {
            log.warn("Update user failed: username '{}' already exists", request.getUserName());
            throw new UserAlreadyExistException(String.format("User with username '%s' already exists", request.getUserName()));
        }

        if (!user.getEmail().equals(request.getEmail()) && this.userRepository.existsByEmail(request.getEmail())) {
            log.warn("Update user failed: email '{}' already exists", request.getEmail());
            throw new UserAlreadyExistException(String.format("User with email '%s' already exists", request.getEmail()));
        }

        this.userMapper.updateEntityFromDto(request, user);

        User updatedUser;
        try {
            updatedUser = this.userRepository.saveAndFlush(user);
        } catch (DataIntegrityViolationException ex) {
            if (DatabaseConstraintUtils.isUniqueConstraintViolation(ex)) {
                log.warn("Concurrent update user conflict for username '{}' or email '{}'",
                        request.getUserName(), request.getEmail());
                throw new UserAlreadyExistException("Username or email already exists");
            }
            throw ex;
        }
        log.info("User with ID: {} updated successfully", user.getId());

        return this.userMapper.toDTO(updatedUser);
    }

    @Override
    @Transactional
    public void deleteUser(final Integer id) {
        log.info("Soft deleting user with ID: {}", id);

        User user = this.userRepository.findByIdForUpdate(id)
                .filter(u -> !u.isDeleted())
                .orElseThrow(() -> new UserNotFoundException(String.format("User not found with id: %d", id)));

        user.setDeleted(true);
        this.userRepository.save(user);
        this.refreshTokenService.revokeAllUserRefreshTokens(user);
        this.tokenBlacklistService.revokeAllUserAccessTokens(user.getUserName());
        log.info("User with ID: {} successfully marked as deleted and sessions revoked", id);
    }

    @Override
    @Transactional
    public UserResponseDto restoreUser(final Integer id) {
        log.info("Restoring soft-deleted user with ID: {}", id);

        User user = this.userRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new UserNotFoundException(String.format("User not found with id: %d", id)));

        if (!user.isDeleted()) {
            log.info("User with ID: {} is already active", id);
            return this.userMapper.toDTO(user);
        }

        user.setDeleted(false);
        User restoredUser = this.userRepository.save(user);
        log.info("User with ID: {} successfully restored", id);

        return this.userMapper.toDTO(restoredUser);
    }

    @Override
    @Transactional(readOnly = true)
    public Page<UserResponseDto> searchUsers(final String keyword, final Pageable pageable) {
        log.info("Searching active users by keyword '{}' with pagination: {}", keyword, pageable);
        return this.userRepository.findByNameContainingIgnoreCase(keyword, pageable)
                .map(this.userMapper::toDTO);
    }
}
