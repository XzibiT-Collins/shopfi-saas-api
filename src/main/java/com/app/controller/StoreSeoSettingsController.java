package com.app.controller;

import com.app.dto.CustomApiResponse;
import com.app.seo.StoreSeoSettings;
import com.app.seo.StoreSeoSettingsService;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * SEO-01: the store owner's search-engine title and meta description (Settings, "Search engines" tab). ADMIN of the
 * resolved tenant only. Not plan-gated: every store may describe itself to search engines.
 */
@RestController
@RequestMapping("/api/v1/admin/store-seo")
public class StoreSeoSettingsController {

    private final StoreSeoSettingsService service;

    public StoreSeoSettingsController(StoreSeoSettingsService service) {
        this.service = service;
    }

    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping
    public ResponseEntity<CustomApiResponse<StoreSeoSettings>> get() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(CustomApiResponse.success(service.get()));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping
    public ResponseEntity<CustomApiResponse<StoreSeoSettings>> put(@Valid @RequestBody StoreSeoSettings request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(CustomApiResponse.success("SEO settings saved", service.save(request)));
    }
}
