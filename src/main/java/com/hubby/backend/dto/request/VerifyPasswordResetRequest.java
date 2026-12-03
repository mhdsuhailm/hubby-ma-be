package com.hubby.backend.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record VerifyPasswordResetRequest(
        @NotBlank @Size(max = 320) String identifier,
        @NotBlank @Pattern(regexp = "^\\d{6}$", message = "Enter the 6-digit code") String otp) { }
