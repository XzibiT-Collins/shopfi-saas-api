package com.app.catalog.media;

/**
 * MEDIA-01: where category images and the extra product images are kept. {@link #store} gets bytes that were already
 * validated ({@code ProductImages.requireValid}); {@link #delete} is best effort and never throws.
 */
public interface CatalogImageStorage {

    /** @throws com.app.exception.ApiCodeException 502 IMAGE_UPLOAD_FAILED when the store is unavailable */
    StoredImage store(byte[] validatedBytes);

    /** Best effort; a failure is logged, never thrown. A null or blank key is ignored. */
    void delete(String publicId);
}
