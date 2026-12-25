package com.ecommerce.service.impl;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import com.ecommerce.constant.SecurityRole;
import com.ecommerce.dto.request.ChangePasswordRequest;
import com.ecommerce.dto.request.ChangeUserRolesRequest;
import com.ecommerce.dto.request.UserRequestDto;
import com.ecommerce.dto.response.UserResponseDto;
import com.ecommerce.exception.BadRequestException;
import com.ecommerce.exception.UserAlreadyExistException;
import com.ecommerce.exception.UserNotFoundException;
import com.ecommerce.mapper.UserMapper;
import com.ecommerce.model.Role;
import com.ecommerce.model.User;
import com.ecommerce.repository.AuthProjectionStateRepository;
import com.ecommerce.repository.RoleRepository;
import com.ecommerce.repository.UserRepository;
import com.ecommerce.service.AuthRevocationOutboxService;
import com.ecommerce.service.RefreshTokenService;
import com.ecommerce.service.UserService;
import com.ecommerce.utils.DatabaseConstraintUtils;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class UserServiceImpl implements UserService {

    private final AuthProjectionStateRepository authProjectionStateRepository;
    private final UserRepository userRepository;
    private final RoleRepository roleRepository;
    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final RefreshTokenService refreshTokenService;
    private final AuthRevocationOutboxService authRevocationOutboxService;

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

        // Lock ordering contract: ProjectionState (S) -> User (X) -> TokenFamily (X, ASC) -> RefreshToken
        this.authProjectionStateRepository.findSingletonForShare();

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
        final Integer targetUserId = user.getId();
        final long newVersion = user.incrementTokenVersion();
        final Instant updatedAt = user.getTokenVersionUpdatedAt();
        this.userRepository.saveAndFlush(user);
        this.refreshTokenService.revokeAllUserRefreshTokens(user);
        this.authRevocationOutboxService.enqueueUserMinTokenVersion(targetUserId, newVersion, updatedAt);
        log.info("Password changed and all active sessions revoked for userId={} (tokenVersion={})", targetUserId, newVersion);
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

        // Lock ordering contract: ProjectionState (S) -> User (X) -> TokenFamily (X, ASC) -> RefreshToken
        this.authProjectionStateRepository.findSingletonForShare();

        User user = this.userRepository.findByIdForUpdate(id)
                .filter(u -> !u.isDeleted())
                .orElseThrow(() -> new UserNotFoundException(String.format("User not found with id: %d", id)));

        user.setDeleted(true);
        final Integer targetUserId = user.getId();
        final long newVersion = user.incrementTokenVersion();
        final Instant updatedAt = user.getTokenVersionUpdatedAt();
        this.userRepository.saveAndFlush(user);
        this.refreshTokenService.revokeAllUserRefreshTokens(user);
        this.authRevocationOutboxService.enqueueUserMinTokenVersion(targetUserId, newVersion, updatedAt);
        log.info("User with ID: {} successfully marked as deleted and sessions revoked (tokenVersion={})", id, newVersion);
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
    @Transactional
    public UserResponseDto changeUserRoles(final Integer id, final ChangeUserRolesRequest request, final String actorUsername) {
        log.info("Changing roles for user ID: {} by actor '{}'", id, actorUsername);

        // Lock ordering contract: ProjectionState (S) -> User (X) -> TokenFamily (X, ASC) -> RefreshToken
        this.authProjectionStateRepository.findSingletonForShare();

        User user = this.userRepository.findByIdForUpdate(id)
                .filter(u -> !u.isDeleted())
                .orElseThrow(() -> new UserNotFoundException(String.format("User not found with id: %d", id)));

        Set<Role> resolvedRoles = new LinkedHashSet<>();
        for (String rawRole : request.getRoles()) {
            String normalized = rawRole.trim().toUpperCase(Locale.ROOT);
            if (normalized.startsWith("ROLE_")) {
                normalized = normalized.substring(5);
            }
            final String lookupName = normalized;
            Role role = this.roleRepository.findFirstByName(lookupName)
                    .or(() -> this.roleRepository.findFirstByName("ROLE_" + lookupName))
                    .orElseThrow(() -> new BadRequestException("Role not found: " + rawRole));
            resolvedRoles.add(role);
        }

        if (user.getUserName().equals(actorUsername)) {
            boolean keepsAdmin = resolvedRoles.stream().anyMatch(role ->
                    SecurityRole.ROLE_ADMIN.equalsIgnoreCase(role.getName())
                            || ("ROLE_" + SecurityRole.ROLE_ADMIN).equalsIgnoreCase(role.getName()));
            if (!keepsAdmin) {
                log.warn("Admin '{}' attempted to remove their own ADMIN role", actorUsername);
                throw new BadRequestException("Admin cannot remove their own ADMIN role");
            }
        }

        Set<String> existingRoleNames = user.getRoles().stream()
                .map(Role::getName)
                .collect(Collectors.toSet());
        Set<String> targetRoleNames = resolvedRoles.stream()
                .map(Role::getName)
                .collect(Collectors.toSet());

        if (existingRoleNames.equals(targetRoleNames)) {
            log.info("Roles unchanged for user ID: {}; skipping session revocation", id);
            return this.userMapper.toDTO(user);
        }

        user.setRoles(new ArrayList<>(resolvedRoles));
        final Integer targetUserId = user.getId();
        final long newVersion = user.incrementTokenVersion();
        final Instant updatedAt = user.getTokenVersionUpdatedAt();
        User updatedUser = this.userRepository.saveAndFlush(user);
        this.refreshTokenService.revokeAllUserRefreshTokens(updatedUser);
        this.authRevocationOutboxService.enqueueUserMinTokenVersion(targetUserId, newVersion, updatedAt);
        log.info("Updated roles to {} and revoked active sessions for user ID: {} (tokenVersion={})",
                targetRoleNames, id, newVersion);

        return this.userMapper.toDTO(updatedUser);
    }

    @Override
    @Transactional(readOnly = true)
    public Page<UserResponseDto> searchUsers(final String keyword, final Pageable pageable) {
        log.info("Searching active users by keyword '{}' with pagination: {}", keyword, pageable);
        return this.userRepository.findByNameContainingIgnoreCase(keyword, pageable)
                .map(this.userMapper::toDTO);
    }
}
