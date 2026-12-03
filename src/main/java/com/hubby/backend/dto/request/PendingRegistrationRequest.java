package com.hubby.backend.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record PendingRegistrationRequest(

        @NotBlank(message = "Full name is required")
        @Size(max = 150, message = "Full name cannot exceed 150 characters")
        String fullName,

        @NotBlank(message = "Phone number is required")
        @Pattern(
                regexp = "^\\+[1-9]\\d{7,14}$",
                message = "Phone number must be in valid E.164 format"
        )
        String phoneNumber,

        @NotBlank(message = "Terms version is required")
        String termsVersion,

        @NotNull(message = "Terms acceptance is required")
        Boolean termsAccepted,

        @NotBlank(message = "Privacy version is required")
        String privacyVersion,

        @NotNull(message = "Privacy acceptance is required")
        Boolean privacyAccepted

) {}