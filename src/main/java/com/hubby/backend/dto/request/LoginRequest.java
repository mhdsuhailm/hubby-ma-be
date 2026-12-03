
package com.hubby.backend.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record LoginRequest(

        @NotBlank(message = "Phone number or email is required") @Size(max = 320, message = "Identifier is too long") String identifier,

        @NotBlank(message = "Password is required") @Size(max = 72, message = "Password is too long") String password

) {
}
