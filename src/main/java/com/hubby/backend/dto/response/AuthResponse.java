
package com.hubby.backend.dto.response;

import java.util.UUID;

public record AuthResponse(

        String accessToken,

        String refreshToken,

        String tokenType,

        long expiresIn,

        UUID userId

) {
}
