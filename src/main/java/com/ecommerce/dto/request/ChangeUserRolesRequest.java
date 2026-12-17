package com.ecommerce.dto.request;

import java.util.Set;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ChangeUserRolesRequest {

    @NotEmpty(message = "Roles must not be empty")
    private Set<@NotBlank(message = "Role name must not be blank") String> roles;
}
