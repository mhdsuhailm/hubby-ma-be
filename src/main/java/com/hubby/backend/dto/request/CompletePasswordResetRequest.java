package com.hubby.backend.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record CompletePasswordResetRequest(
        @NotBlank String resetToken,
        @NotBlank @Size(min = 12, max = 72, message = "Password must contain 12 to 72 characters")
        @Pattern(regexp = "^(?=.*[a-z])(?=.*[A-Z])(?=.*\\d)(?=.*[^A-Za-z\\d]).+$",
                message = "Password must contain uppercase, lowercase, number and special character") String password) { }
