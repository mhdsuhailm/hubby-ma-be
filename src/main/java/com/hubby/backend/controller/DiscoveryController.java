package com.hubby.backend.controller;

import com.hubby.backend.service.DiscoveryService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.security.Principal;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/discovery")
public class DiscoveryController {
    private final DiscoveryService discovery;

    public DiscoveryController(DiscoveryService discovery) { this.discovery = discovery; }

    @GetMapping
    public Map<String, Object> list(Principal principal, @RequestParam(defaultValue = "20") int limit) {
        return discovery.suggest(UUID.fromString(principal.getName()), limit);
    }

    @PostMapping("/{profileId}/action")
    public Map<String, Object> action(Principal principal, @PathVariable UUID profileId,
                                      @RequestBody Map<String, String> request) {
        return discovery.recordAction(UUID.fromString(principal.getName()), profileId, request.get("action"));
    }
}
