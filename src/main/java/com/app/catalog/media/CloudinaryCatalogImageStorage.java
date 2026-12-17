package com.app.catalog.media;

import com.app.exception.ApiCodeException;
import com.app.utils.CloudinaryFileUploadUtil;
import com.cloudinary.Cloudinary;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/**
 * MEDIA-01: Cloudinary-backed {@link CatalogImageStorage}. Same folder and options as the main product image
 * ({@link CloudinaryFileUploadUtil}), but the storage key is kept so a replaced or removed image can be deleted.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CloudinaryCatalogImageStorage implements CatalogImageStorage {

    static final String FOLDER = "images";

    private final Cloudinary cloudinary;

    @Override
    public StoredImage store(byte[] validatedBytes) {
        Map<String, Object> options = new HashMap<>();
        options.put("folder", FOLDER);
        options.put("resource_type", "image");
        try {
            Map<?, ?> results = cloudinary.uploader().upload(validatedBytes, options);
            Object url = results.get("secure_url");
            Object publicId = results.get("public_id");
            if (!(url instanceof String u) || u.isBlank()) {
                throw uploadFailed();
            }
            log.info("Uploaded catalog image, storage key: {}", publicId);
            return new StoredImage(u, publicId instanceof String p && !p.isBlank() ? p : null);
        } catch (ApiCodeException e) {
            throw e;
        } catch (Exception e) {
            log.error("Catalog image upload failed: {}", e.getClass().getName());
            throw uploadFailed();
        }
    }

    @Override
    public void delete(String publicId) {
        if (publicId == null || publicId.isBlank()) {
            return;
        }
        try {
            Map<String, Object> options = new HashMap<>();
            options.put("resource_type", "image");
            options.put("invalidate", true);
            cloudinary.uploader().destroy(publicId, options);
        } catch (Exception e) {
            log.warn("Best-effort catalog image delete failed for {}: {}", publicId, e.getClass().getSimpleName());
        }
    }

    private static ApiCodeException uploadFailed() {
        return new ApiCodeException(HttpStatus.BAD_GATEWAY, CloudinaryFileUploadUtil.IMAGE_UPLOAD_FAILED,
                "Image storage is unavailable; nothing was saved");
    }
}
