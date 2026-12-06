package com.app.dto.auth.request;

import com.app.validation.ValidPassword;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

public record RegistrationRequest(
        @NotBlank @NotNull String email,
//        @NotBlank @NotNull String username,
        @NotBlank @NotNull String fullName,
        @NotBlank @NotNull @ValidPassword String password,
        @NotBlank @NotNull String confirmPassword
) {
}
