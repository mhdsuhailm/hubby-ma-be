package com.hubby.backend.controller;

import com.hubby.backend.dto.request.SaveProfileOnboardingRequest;
import com.hubby.backend.service.ProfileOnboardingService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/profile/onboarding")
public class ProfileOnboardingController {
    private final ProfileOnboardingService service;

    public ProfileOnboardingController(ProfileOnboardingService service) { this.service = service; }

    @GetMapping
    public Map<String, Object> get(Principal principal) {
        return service.get(UUID.fromString(principal.getName()));
    }

    @PutMapping
    public Map<String, Object> save(Principal principal, @Valid @RequestBody SaveProfileOnboardingRequest request) {
        return service.save(UUID.fromString(principal.getName()), request);
    }
}
