package com.hubby.backend.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hubby.backend.repository.ProfileRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;

import java.time.Duration;
import java.time.LocalDate;
import java.time.Period;
import java.util.*;

@Service
public class DiscoveryService {
    private final ProfileRepository profiles;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper = new ObjectMapper();
    private final S3Presigner presigner;
    private final String bucket;

    public DiscoveryService(ProfileRepository profiles, JdbcTemplate jdbc,
                           S3Presigner presigner, @Value("${hubby.storage.s3.bucket}") String bucket) {
        this.profiles = profiles;
        this.jdbc = jdbc;
        this.presigner = presigner;
        this.bucket = bucket;
    }

    @Transactional
    public Map<String, Object> suggest(UUID userId, int requestedLimit) {
        int limit = Math.max(1, Math.min(requestedLimit, 50));
        UUID viewer = profiles.findByUserIdAndDeletedAtIsNull(userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Profile not found")).getId();
        Map<String, Object> ownAnswers = jdbc.query(
                "SELECT answers FROM profile_onboarding_drafts WHERE profile_id = ? AND completed",
                rs -> rs.next() ? json(rs.getString("answers")) : Map.of(), viewer);
        if (ownAnswers.isEmpty()) return Map.of("profiles", List.of(), "hasUnseen", false);

        List<Map<String, Object>> candidates = jdbc.query(
                "SELECT p.id, p.full_name, p.gender, p.date_of_birth, p.created_at, p.verification_status, d.answers, " +
                "(SELECT ph.storage_path FROM profile_photos ph WHERE ph.profile_id=p.id AND ph.deleted_at IS NULL AND ph.moderation_status='approved' ORDER BY ph.is_primary DESC, ph.display_order, ph.created_at LIMIT 1) AS photo_path " +
                "FROM profiles p JOIN profile_onboarding_drafts d ON d.profile_id=p.id AND d.completed " +
                "WHERE p.id<>? AND p.is_active AND p.is_discoverable AND p.deleted_at IS NULL AND p.verification_status='verified' " +
                "AND NOT EXISTS (SELECT 1 FROM user_blocks b WHERE b.blocker_profile_id=? AND b.blocked_profile_id=p.id AND b.unblocked_at IS NULL AND b.deleted_at IS NULL) " +
                "AND NOT EXISTS (SELECT 1 FROM user_blocks b WHERE b.blocker_profile_id=p.id AND b.blocked_profile_id=? AND b.unblocked_at IS NULL AND b.deleted_at IS NULL) " +
                "AND NOT EXISTS (SELECT 1 FROM discovery_seen_profiles s WHERE s.viewer_profile_id=? AND s.suggested_profile_id=p.id AND s.action IN ('liked','passed')) " +
                "AND NOT EXISTS (SELECT 1 FROM matches m WHERE m.status='active' AND ((m.profile_id_1=? AND m.profile_id_2=p.id) OR (m.profile_id_2=? AND m.profile_id_1=p.id)))",
                (rs, row) -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", rs.getObject("id", UUID.class).toString());
                    item.put("name", rs.getString("full_name"));
                    item.put("gender", rs.getString("gender"));
                    item.put("dateOfBirth", rs.getDate("date_of_birth") == null ? null : rs.getDate("date_of_birth").toLocalDate().toString());
                    item.put("joinedAt", rs.getTimestamp("created_at").toInstant().toString());
                    item.put("verified", "verified".equals(rs.getString("verification_status")));
                    item.put("answers", json(rs.getString("answers")));
                    item.put("photo", signedUrl(rs.getString("photo_path")));
                    return item;
                }, viewer, viewer, viewer, viewer, viewer, viewer);

        Map<String, Object> ownPreferences = map(ownAnswers.get("preferences"));
        String viewerGender = normalizeGender(ownAnswers.get("gender"));
        List<Map<String, Object>> unseen = new ArrayList<>();
        candidates.removeIf(candidate -> {
            Map<String, Object> answer = map(candidate.get("answers"));
            String candidateGender = normalizeGender(answer.get("gender"));
            return viewerGender != null && viewerGender.equals(candidateGender);
        });
        for (Map<String, Object> candidate : candidates) {
            UUID id = UUID.fromString((String) candidate.get("id"));
            Map<String, Object> answers = map(candidate.remove("answers"));
            candidate.put("createdFor", answers.getOrDefault("createdFor", ""));
            candidate.put("age", age(answers.get("dateOfBirth")));
            candidate.put("height", answers.getOrDefault("height", ""));
            candidate.put("education", map(answers.get("qualification")).getOrDefault("highestQualification", ""));
            candidate.put("occupation", answers.getOrDefault("profession", ""));
            candidate.put("city", map(answers.get("location")).getOrDefault("city", ""));
            candidate.put("matchPercent", score(ownPreferences, answers, candidate));
            Boolean seen = jdbc.query("SELECT EXISTS(SELECT 1 FROM discovery_seen_profiles WHERE viewer_profile_id=? AND suggested_profile_id=?)",
                    rs -> rs.next() && rs.getBoolean(1), viewer, id);
            if (!Boolean.TRUE.equals(seen)) unseen.add(candidate);
        }
        boolean hasUnseen = !unseen.isEmpty();
        List<Map<String, Object>> ordered = hasUnseen ? unseen : candidates;
        ordered.sort(Comparator.<Map<String, Object>>comparingInt(item -> (Integer) item.get("matchPercent")).reversed()
                .thenComparing(item -> String.valueOf(item.get("joinedAt")), Comparator.reverseOrder()));
        // New profiles are delivered in small batches. Once they've all been seen, return the full
        // merged ranking so the app can continue through the established profile pool.
        List<Map<String, Object>> page = hasUnseen ? ordered.stream().limit(limit).toList() : ordered;
        for (Map<String, Object> item : page) {
            jdbc.update("INSERT INTO discovery_seen_profiles(viewer_profile_id,suggested_profile_id) VALUES (?,?) ON CONFLICT DO NOTHING",
                    viewer, UUID.fromString((String) item.get("id")));
        }
        return Map.of("profiles", page, "hasUnseen", hasUnseen, "newBatchComplete", hasUnseen && unseen.size() <= limit);
    }

    @Transactional
    public Map<String, Object> recordAction(UUID userId, UUID suggestedId, String action) {
        if (!"like".equals(action) && !"pass".equals(action))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Action must be like or pass");
        UUID viewer = profiles.findByUserIdAndDeletedAtIsNull(userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Profile not found")).getId();
        if (viewer.equals(suggestedId)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "You cannot act on your own profile");
        Boolean eligible = jdbc.query("SELECT EXISTS(SELECT 1 FROM profiles p WHERE p.id=? AND p.is_active AND p.is_discoverable AND p.verification_status='verified' AND p.deleted_at IS NULL " +
                        "AND NOT EXISTS (SELECT 1 FROM user_blocks b WHERE (b.blocker_profile_id=? AND b.blocked_profile_id=p.id OR b.blocker_profile_id=p.id AND b.blocked_profile_id=?) AND b.unblocked_at IS NULL))",
                rs -> rs.next() && rs.getBoolean(1), suggestedId, viewer, viewer);
        if (!Boolean.TRUE.equals(eligible)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Profile is no longer available");
        String recordedAction = "like".equals(action) ? "liked" : "passed";
        jdbc.update("INSERT INTO discovery_seen_profiles(viewer_profile_id,suggested_profile_id,action) VALUES (?,?,?) " +
                "ON CONFLICT (viewer_profile_id,suggested_profile_id) DO UPDATE SET action=EXCLUDED.action",
                viewer, suggestedId, recordedAction);
        if ("like".equals(action)) {
            jdbc.update("INSERT INTO interests(sender_profile_id,receiver_profile_id,status) VALUES (?,?,'pending') " +
                    "ON CONFLICT (sender_profile_id,receiver_profile_id) WHERE status IN ('pending','accepted') DO NOTHING",
                    viewer, suggestedId);
        }
        return Map.of("profileId", suggestedId, "action", recordedAction);
    }

    private int score(Map<String, Object> preferences, Map<String, Object> answers, Map<String, Object> candidate) {
        Map<String, Object> prefs = preferences;
        int points = 0, possible = 0;
        LocalDate dob = null;
        try { dob = LocalDate.parse(String.valueOf(answers.get("dateOfBirth"))); } catch (Exception ignored) { }
        if (dob != null) {
            int age = Period.between(dob, LocalDate.now()).getYears();
            Integer min = number(prefs.get("ageMin")), max = number(prefs.get("ageMax"));
            if (min != null || max != null) { possible += 2; if ((min == null || age >= min) && (max == null || age <= max)) points += 2; }
        }
        Map<String, Object> profile = answers;
        Map<String, Object> location = map(profile.get("location"));
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("religions", profile.get("religion")); fields.put("sects", profile.get("sect"));
        fields.put("maritalStatus", profile.get("maritalStatus")); fields.put("education", map(profile.get("qualification")).get("highestQualification"));
        fields.put("career", profile.get("profession")); fields.put("language", profile.get("motherTongue"));
        fields.put("ethnicity", profile.get("ethnicity")); fields.put("diet", profile.get("dietaryHabits"));
        fields.put("smoking", profile.get("smoking")); fields.put("alcohol", profile.get("alcohol"));
        fields.put("cities", location.getOrDefault("city", profile.get("city")));
        fields.put("countries", location.get("country"));
        for (Map.Entry<String, Object> entry : fields.entrySet()) {
            Object target = prefs.get(entry.getKey());
            if (target == null || empty(target) || entry.getValue() == null || empty(entry.getValue()) || wildcard(target)) continue;
            possible++;
            if (matches(target, entry.getValue())) points++;
        }
        return possible == 0 ? 0 : Math.round(points * 100f / possible);
    }

    private boolean matches(Object preference, Object value) {
        if (preference instanceof Collection<?> collection) return collection.stream().anyMatch(item -> same(item, value));
        return same(preference, value);
    }
    private boolean same(Object a, Object b) { return String.valueOf(a).trim().equalsIgnoreCase(String.valueOf(b).trim()); }
    private boolean empty(Object value) { return value instanceof Collection<?> c ? c.isEmpty() : String.valueOf(value).isBlank(); }
    private boolean wildcard(Object value) {
        Collection<?> choices = value instanceof Collection<?> collection ? collection : List.of(value);
        return choices.stream().map(String::valueOf).anyMatch(choice -> choice.equalsIgnoreCase("doesn't matter") || choice.equalsIgnoreCase("no preference"));
    }
    private String normalizeGender(Object value) {
        if (value == null) return null;
        return switch (String.valueOf(value).trim().toLowerCase(Locale.ROOT)) {
            case "male", "man", "groom", "son", "brother" -> "male";
            case "female", "woman", "bride", "daughter", "sister" -> "female";
            default -> null;
        };
    }    private Integer number(Object value) { try { return value == null ? null : Integer.valueOf(String.valueOf(value)); } catch (NumberFormatException e) { return null; } }
    private Integer age(Object dateOfBirth) { try { return Period.between(LocalDate.parse(String.valueOf(dateOfBirth)), LocalDate.now()).getYears(); } catch (Exception e) { return null; } }
    @SuppressWarnings("unchecked") private Map<String, Object> map(Object value) { return value instanceof Map<?, ?> ? (Map<String, Object>) value : Map.of(); }
    private Map<String, Object> json(String value) { try { return mapper.readValue(value, new TypeReference<>() {}); } catch (Exception e) { return Map.of(); } }
    private String signedUrl(String key) {
        if (key == null || key.isBlank()) return null;
        var request = GetObjectRequest.builder().bucket(bucket).key(key).build();
        return presigner.presignGetObject(GetObjectPresignRequest.builder().signatureDuration(Duration.ofMinutes(15)).getObjectRequest(request).build()).url().toString();
    }
}
