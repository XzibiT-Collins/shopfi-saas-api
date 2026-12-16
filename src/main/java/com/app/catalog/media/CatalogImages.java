package com.app.catalog.media;

import com.app.exception.BadRequestException;
import com.app.exception.InputOutputException;
import com.app.utils.AfterCommit;
import com.app.utils.ProductImages;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;

/**
 * MEDIA-01: validation and storage of a category image or an extra product image. The checks are the main product
 * image's (API-03, {@link ProductImages}): PNG, JPEG or WebP decided from the bytes, at most 5 MB (413), else 400.
 * Old images are deleted from storage only after the database change commits ({@link #deleteAfterCommit}); an image
 * uploaded for a change that then fails is deleted again by the caller ({@link #discard}).
 */
@Component
@RequiredArgsConstructor
public class CatalogImages {

    private final CatalogImageStorage storage;

    /** True when the part was sent with content (an empty file part counts as "not sent"). */
    public static boolean present(MultipartFile file) {
        return file != null && !file.isEmpty();
    }

    /** Validates then stores {@code file}; {@code subject} names it in the messages ("Category image", "Product image"). */
    public StoredImage upload(MultipartFile file, String subject) {
        if (!present(file)) {
            throw new BadRequestException(subject + " is required");
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new InputOutputException("Could not read the uploaded image");
        }
        ProductImages.requireValid(bytes, subject);
        return storage.store(bytes);
    }

    /** Deletes {@code publicId} from storage once the current transaction commits (at once outside one). */
    public void deleteAfterCommit(String publicId) {
        if (publicId != null && !publicId.isBlank()) {
            AfterCommit.run(() -> storage.delete(publicId));
        }
    }

    /** Deletes an image that was uploaded for a change that did not happen. */
    public void discard(StoredImage image) {
        if (image != null) {
            storage.delete(image.publicId());
        }
    }
}
