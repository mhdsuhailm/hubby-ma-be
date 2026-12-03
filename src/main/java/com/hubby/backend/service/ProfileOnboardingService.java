package com.hubby.backend.service;

import com.hubby.backend.dto.request.SaveProfileOnboardingRequest;
import com.hubby.backend.entity.ProfileOnboardingDraft;
import com.hubby.backend.repository.ProfileOnboardingDraftRepository;
import com.hubby.backend.repository.ProfileRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.UUID;

@Service
public class ProfileOnboardingService {
    private final ProfileRepository profiles;
    private final ProfileOnboardingDraftRepository drafts;

    public ProfileOnboardingService(ProfileRepository profiles, ProfileOnboardingDraftRepository drafts) {
        this.profiles = profiles;
        this.drafts = drafts;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> get(UUID userId) {
        UUID profileId = profiles.findByUserIdAndDeletedAtIsNull(userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Profile not found"))
                .getId();
        return drafts.findById(profileId)
                .map(draft -> Map.<String, Object>of("answers", draft.getAnswers(), "step", draft.getCurrentStep(), "completed", draft.isCompleted()))
                .orElseGet(() -> Map.of("answers", Map.of(), "step", 0, "completed", false));
    }

    @Transactional
    public Map<String, Object> save(UUID userId, SaveProfileOnboardingRequest request) {
        UUID profileId = profiles.findByUserIdAndDeletedAtIsNull(userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Profile not found"))
                .getId();
        ProfileOnboardingDraft draft = drafts.findById(profileId).orElseGet(ProfileOnboardingDraft::new);
        draft.setProfileId(profileId);
        draft.setAnswers(request.answers());
        draft.setCurrentStep(request.step());
        draft.setCompleted(request.completed());
        ProfileOnboardingDraft saved = drafts.save(draft);
        return Map.of("answers", saved.getAnswers(), "step", saved.getCurrentStep(), "completed", saved.isCompleted());
    }
}
