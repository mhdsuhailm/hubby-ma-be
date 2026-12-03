package com.hubby.backend.dto.request;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

import java.util.Map;

public record SaveProfileOnboardingRequest(
        @NotNull Map<String, Object> answers,
        @PositiveOrZero int step,
        boolean completed) { }
