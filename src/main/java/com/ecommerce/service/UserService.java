package com.ecommerce.service;

import java.util.List;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import com.ecommerce.dto.request.ChangePasswordRequest;
import com.ecommerce.dto.request.ChangeUserRolesRequest;
import com.ecommerce.dto.request.UserRequestDto;
import com.ecommerce.dto.response.UserResponseDto;
import com.ecommerce.model.User;

public interface UserService {

    List<UserResponseDto> getAllUsers();

    Page<UserResponseDto> getAllUsers(Pageable pageable);

    UserResponseDto getUserById(Integer id);

    UserResponseDto getUserByUsername(String username);

    User getUserEntityByUsername(String username);

    UserResponseDto updateCurrentUser(String username, UserRequestDto request);

    void changePassword(String username, ChangePasswordRequest request);

    UserResponseDto updateUser(Integer id, UserRequestDto request);

    void deleteUser(Integer id);

    UserResponseDto restoreUser(Integer id);

    UserResponseDto changeUserRoles(Integer id, ChangeUserRolesRequest request, String actorUsername);

    Page<UserResponseDto> searchUsers(String keyword, Pageable pageable);
}
