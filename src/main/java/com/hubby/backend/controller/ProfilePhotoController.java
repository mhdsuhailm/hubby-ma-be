package com.hubby.backend.controller;

import com.hubby.backend.service.ProfilePhotoService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/profile/photos")
public class ProfilePhotoController {
    private final ProfilePhotoService photos;

    public ProfilePhotoController(ProfilePhotoService photos) { this.photos = photos; }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> upload(Principal principal,
                                      @RequestParam("file") MultipartFile file,
                                      @RequestParam(defaultValue = "false") boolean primary) {
        return photos.upload(UUID.fromString(principal.getName()), file, primary);
    }

    @GetMapping
    public List<Map<String, Object>> list(Principal principal) {
        return photos.list(UUID.fromString(principal.getName()));
    }

    @DeleteMapping("/{photoId}")
    public void delete(Principal principal, @PathVariable UUID photoId) {
        photos.delete(UUID.fromString(principal.getName()), photoId);
    }

    @PutMapping("/{photoId}/primary")
    public void setPrimary(Principal principal, @PathVariable UUID photoId) {
        photos.setPrimary(UUID.fromString(principal.getName()), photoId);
    }
}
