package com.hubby.backend.service;

import com.hubby.backend.entity.Profile;
import com.hubby.backend.repository.ProfileRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Service
public class ProfilePhotoService {
    private static final long MAX_BYTES = 10L * 1024L * 1024L;
    private static final Duration URL_LIFETIME = Duration.ofMinutes(15);
    private final ProfileRepository profiles;
    private final JdbcTemplate jdbc;
    private final S3Client s3;
    private final S3Presigner presigner;
    private final String bucket;

    public ProfilePhotoService(ProfileRepository profiles, JdbcTemplate jdbc, S3Client s3,
                               S3Presigner presigner,
                               @Value("${hubby.storage.s3.bucket}") String bucket) {
        this.profiles = profiles;
        this.jdbc = jdbc;
        this.s3 = s3;
        this.presigner = presigner;
        this.bucket = bucket;
    }

    @Transactional
    public Map<String, Object> upload(UUID userId, MultipartFile file, boolean primary) {
        if (file == null || file.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a photo to upload.");
        }
        if (file.getSize() > MAX_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Each photo must be 10 MB or smaller.");
        }
        String contentType = file.getContentType() == null ? "" : file.getContentType().toLowerCase();
        String extension = extensionFor(contentType);
        if (extension == null) {
            throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Upload a JPEG, PNG, WebP, or HEIC photo.");
        }

        Profile profile = profiles.findByUserIdAndDeletedAtIsNull(userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Profile not found"));
        // Serialize uploads for one profile so its S3 filenames and display_order stay aligned.
        jdbc.queryForObject("SELECT id FROM profiles WHERE id = ? FOR UPDATE", UUID.class, profile.getId());
        Integer nextOrder = jdbc.queryForObject(
                "SELECT COALESCE(MAX(display_order), -1) + 1 FROM profile_photos WHERE profile_id = ? AND deleted_at IS NULL",
                Integer.class, profile.getId());
        int displayOrder = nextOrder == null ? 0 : nextOrder;
        String orderedName = String.format(Locale.ROOT, "%04d-%s.%s", displayOrder + 1, UUID.randomUUID(), extension);
        String key = "users/" + userId + "/photos/" + orderedName;
        try {
            s3.putObject(PutObjectRequest.builder().bucket(bucket).key(key).contentType(contentType).build(),
                    RequestBody.fromBytes(file.getBytes()));
        } catch (IOException | S3Exception exception) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Could not store the photo in AWS. Please try again.", exception);
        }

        try {
            if (primary) {
                jdbc.update("UPDATE profile_photos SET is_primary = false, updated_at = now() WHERE profile_id = ? AND is_primary AND deleted_at IS NULL", profile.getId());
            }
            UUID photoId = jdbc.queryForObject(
                    "INSERT INTO profile_photos(profile_id, slot_type, storage_path, is_primary, display_order) VALUES (?, 'general'::photo_slot_type, ?, ?, ?) RETURNING id",
                    UUID.class, profile.getId(), key, primary, displayOrder);
            return Map.of("id", photoId, "isPrimary", primary, "url", signedUrl(key), "displayOrder", displayOrder);
        } catch (RuntimeException exception) {
            try { s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(key).build()); }
            catch (S3Exception ignored) { /* Keep the database error as the useful failure. */ }
            throw exception;
        }
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(UUID userId) {
        Profile profile = profiles.findByUserIdAndDeletedAtIsNull(userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Profile not found"));
        return jdbc.query("SELECT id, storage_path, is_primary, display_order FROM profile_photos WHERE profile_id = ? AND deleted_at IS NULL ORDER BY is_primary DESC, display_order, created_at",
                (rs, row) -> Map.of(
                        "id", rs.getObject("id", UUID.class),
                        "isPrimary", rs.getBoolean("is_primary"),
                        "displayOrder", rs.getInt("display_order"),
                        "url", signedUrl(rs.getString("storage_path"))), profile.getId());
    }

    @Transactional
    public void delete(UUID userId, UUID photoId) {
        Profile profile = profiles.findByUserIdAndDeletedAtIsNull(userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Profile not found"));
        Map<String, Object> photo;
        try {
            photo = jdbc.queryForMap(
                    "SELECT storage_path, is_primary FROM profile_photos WHERE id = ? AND profile_id = ? AND deleted_at IS NULL FOR UPDATE",
                    photoId, profile.getId());
        } catch (EmptyResultDataAccessException exception) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Photo not found");
        }

        jdbc.update("UPDATE profile_photos SET deleted_at = now(), is_primary = false, updated_at = now() WHERE id = ?", photoId);
        if (Boolean.TRUE.equals(photo.get("is_primary"))) {
            List<UUID> remaining = jdbc.query(
                    "SELECT id FROM profile_photos WHERE profile_id = ? AND deleted_at IS NULL ORDER BY display_order, created_at LIMIT 1 FOR UPDATE",
                    (rs, row) -> rs.getObject("id", UUID.class), profile.getId());
            if (!remaining.isEmpty()) {
                jdbc.update("UPDATE profile_photos SET is_primary = true, updated_at = now() WHERE id = ?", remaining.get(0));
            }
        }

        try {
            s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key((String) photo.get("storage_path")).build());
        } catch (S3Exception exception) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Could not remove the photo from storage. Please try again.", exception);
        }
    }

    @Transactional
    public void setPrimary(UUID userId, UUID photoId) {
        Profile profile = profiles.findByUserIdAndDeletedAtIsNull(userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Profile not found"));
        jdbc.queryForObject("SELECT id FROM profiles WHERE id = ? FOR UPDATE", UUID.class, profile.getId());
        List<UUID> photo = jdbc.query(
                "SELECT id FROM profile_photos WHERE id = ? AND profile_id = ? AND deleted_at IS NULL FOR UPDATE",
                (rs, row) -> rs.getObject("id", UUID.class), photoId, profile.getId());
        if (photo.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Photo not found");
        }
        jdbc.update("UPDATE profile_photos SET is_primary = false, updated_at = now() WHERE profile_id = ? AND is_primary AND deleted_at IS NULL", profile.getId());
        jdbc.update("UPDATE profile_photos SET is_primary = true, updated_at = now() WHERE id = ?", photoId);
    }

    private String signedUrl(String key) {
        var request = GetObjectRequest.builder().bucket(bucket).key(key).build();
        var presigned = presigner.presignGetObject(GetObjectPresignRequest.builder()
                .signatureDuration(URL_LIFETIME).getObjectRequest(request).build());
        return presigned.url().toString();
    }

    private String extensionFor(String type) {
        return switch (type) {
            case "image/jpeg", "image/jpg" -> "jpg";
            case "image/png" -> "png";
            case "image/webp" -> "webp";
            case "image/heic", "image/heif" -> "heic";
            default -> null;
        };
    }
}
