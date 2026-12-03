package com.hubby.backend.dto.response;

import java.util.UUID;

public record StartRegistrationResponse(

        String message,

        UUID registrationId,

        /** True when this registration's e-mail has already been verified (e.g. the app re-synced after an edit). */
        boolean emailVerified

) {
}
