
package com.hubby.backend.dto.request;

import jakarta.validation.constraints.NotBlank;

public record FirebaseTokenRequest(

        @NotBlank(message = "Firebase ID token is required") String idToken

) {
}
