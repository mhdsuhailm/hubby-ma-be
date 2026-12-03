
package com.hubby.backend.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.UUID;

@Service
public class JwtService {

    private final JwtEncoder jwtEncoder;
    private final JwtDecoder jwtDecoder;
    private final long expirySeconds;

    public JwtService(
            JwtEncoder jwtEncoder,
            JwtDecoder jwtDecoder,
            @Value("${JWT_ACCESS_EXPIRY_SECONDS:900}") long expirySeconds) {

        if (expirySeconds < 60 || expirySeconds > 3600) {
            throw new IllegalArgumentException("Access token expiry must be between 60 and 3600 seconds");
        }

        this.jwtEncoder = jwtEncoder;
        this.jwtDecoder = jwtDecoder;
        this.expirySeconds = expirySeconds;
    }

    public String generateAccessToken(UUID userId) {

        Instant now = Instant.now();

        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer("hubby-api")
                .issuedAt(now)
                .expiresAt(now.plusSeconds(expirySeconds))
                .subject(userId.toString())
                .claim("token_type", "access")
                .build();

        JwsHeader header = JwsHeader
                .with(MacAlgorithm.HS256)
                .build();

        return jwtEncoder.encode(
                JwtEncoderParameters.from(header, claims))
                .getTokenValue();
    }

    public UUID validateAccessToken(String token) {

        Jwt jwt = jwtDecoder.decode(token);

        if (!"access".equals(jwt.getClaimAsString("token_type"))) {
            throw new JwtException("Invalid token type");
        }

        return UUID.fromString(jwt.getSubject());
    }

    public long getExpirySeconds() {
        return expirySeconds;
    }
}
