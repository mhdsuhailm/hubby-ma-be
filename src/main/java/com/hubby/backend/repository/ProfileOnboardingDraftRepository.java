package com.hubby.backend.repository;

import com.hubby.backend.entity.ProfileOnboardingDraft;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface ProfileOnboardingDraftRepository extends JpaRepository<ProfileOnboardingDraft, UUID> { }
