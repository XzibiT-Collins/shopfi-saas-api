package com.app.platform.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * SLUG-01 {@code GET /platform/onboarding/slug-availability} data (onboarding.md section 5c). Deliberately only these three
 * fields: never a tenant id, status or any other hint about who holds a taken slug. {@code reason} is always present
 * ({@code null} when available), so it is serialised even when null.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
@Schema(name = "SlugAvailability", description = "Whether POST /signup would accept the slug right now")
public record SlugAvailabilityResponse(
        @Schema(description = "The normalised slug (trimmed, lower case); null when the input fails the slug rule", nullable = true,
                example = "acme-store")
        String slug,
        @Schema(description = "True exactly when POST /signup would accept this slug right now")
        boolean available,
        @Schema(description = "Null when available; TAKEN, RESERVED or INVALID otherwise", nullable = true)
        Reason reason) {

    public enum Reason { TAKEN, RESERVED, INVALID }

    /**
     * The only shapes a client may see: available exactly when reason is null; a slug unless INVALID, and no slug when INVALID.
     * Any other combination is a programming error, refused here rather than sent.
     */
    public SlugAvailabilityResponse {
        if (available != (reason == null)) {
            throw new IllegalArgumentException("available must be true exactly when reason is null");
        }
        if ((reason == Reason.INVALID) != (slug == null)) {
            throw new IllegalArgumentException("slug must be null exactly when reason is INVALID");
        }
    }

    public static SlugAvailabilityResponse free(String slug) {
        return new SlugAvailabilityResponse(slug, true, null);
    }

    public static SlugAvailabilityResponse taken(String slug) {
        return new SlugAvailabilityResponse(slug, false, Reason.TAKEN);
    }

    public static SlugAvailabilityResponse reserved(String slug) {
        return new SlugAvailabilityResponse(slug, false, Reason.RESERVED);
    }

    /** The raw input is never echoed back. */
    public static SlugAvailabilityResponse invalid() {
        return new SlugAvailabilityResponse(null, false, Reason.INVALID);
    }
}
