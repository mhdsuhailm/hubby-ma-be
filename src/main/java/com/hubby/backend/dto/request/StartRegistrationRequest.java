
package com.hubby.backend.dto.request;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record StartRegistrationRequest(

                @NotBlank(message = "Full name is required") @Size(max = 150) String fullName,

                @NotBlank(message = "Phone number is required") @Pattern(regexp = "^\\+[1-9]\\d{7,14}$", message = "Enter a valid phone number in international format") String phoneNumber,

                @Email(message = "Enter a valid email address") @Size(max = 320) String email,

                @AssertTrue(message = "You must accept the Terms and Privacy Policy") boolean consentAccepted

) {
}
