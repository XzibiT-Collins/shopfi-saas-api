package com.app.catalog.media;

/** MEDIA-01: an image the catalog image storage accepted: its public HTTPS URL and its storage key (for deletion). */
public record StoredImage(String url, String publicId) {
}
