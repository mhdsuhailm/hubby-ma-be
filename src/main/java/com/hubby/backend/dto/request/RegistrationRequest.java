
package com.hubby.backend.dto.request;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record RegistrationRequest(

        @NotBlank(message = "Full name is required") @Size(max = 150) String fullName,

        @NotBlank(message = "Phone number is required") @Pattern(regexp = "^\\+[1-9]\\d{7,14}$", message = "Enter a valid phone number") String phoneNumber,

        @Email(message = "Enter a valid email address") String email,

        @NotBlank(message = "Password is required") @Size(min = 8, max = 72) String password

) {
}
