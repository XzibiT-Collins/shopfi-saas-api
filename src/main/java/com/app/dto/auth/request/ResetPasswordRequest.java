package com.app.dto.auth.request;

import com.app.validation.ValidPassword;
import jakarta.validation.constraints.NotBlank;

public record ResetPasswordRequest(
        @NotBlank(message = "Password is required")
        @ValidPassword
        String password,
        @NotBlank(message = "Confirm password is required")
        @ValidPassword
        String confirmPassword
) {
}
