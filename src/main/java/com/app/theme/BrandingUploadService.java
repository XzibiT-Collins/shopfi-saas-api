package com.app.theme;

import com.app.tenancy.TenantContext;
import com.app.tenancy.TenantScope;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Validates and stores tenant branding images. The type is decided by sniffing magic bytes (PNG/JPEG/WebP
 * only); the client's Content-Type must agree but is never trusted and the filename is ignored. The Cloudinary
 * folder is {@code <storage.cloudinary.folder>/<tenantSlug>/branding} with the slug taken from {@link TenantContext}, never
 * from input; if no tenant is bound the call fails.
 */
@Service
public class BrandingUploadService {

    public static final int MAX_DIMENSION_PX = 4096;
    public static final long LOGO_MAX_BYTES = 2L * 1024 * 1024;
    public static final long BACKGROUND_MAX_BYTES = 5L * 1024 * 1024;
    public static final long SECTION_IMAGE_MAX_BYTES = 5L * 1024 * 1024;
    /** FAVICON-01: the store's own tab / home-screen icon. */
    public static final long FAVICON_MAX_BYTES = 1L * 1024 * 1024;
    /** FAVICON-01: smallest side of a favicon; the storefront asks for 16..180 px square crops of it. */
    public static final int FAVICON_MIN_PX = 48;
    /** FAVICON-01: a favicon must be square, or nearly: the longer side may be at most 10% longer than the shorter. */
    public static final double FAVICON_MAX_ASPECT = 1.10;

    private static final Pattern SLUG = Pattern.compile("^[a-z0-9](?:[a-z0-9-]{0,38}[a-z0-9])?$");
    private static final Pattern SECTION_ID = Pattern.compile("^[a-z0-9][a-z0-9-]{0,39}$");

    public enum Kind {
        LOGO(LOGO_MAX_BYTES),
        BACKGROUND(BACKGROUND_MAX_BYTES),
        SECTION_IMAGE(SECTION_IMAGE_MAX_BYTES),
        FAVICON(FAVICON_MAX_BYTES);

        final long maxBytes;

        Kind(long maxBytes) {
            this.maxBytes = maxBytes;
        }
    }

    /** BRAND-01: allowed values of {@code storage.cloudinary.folder} (no '_', so it can never look like a transformation). */
    public static final Pattern FOLDER = Pattern.compile("^[a-z0-9][a-z0-9-]{0,63}$");

    private final BrandingStorage storage;
    private final String rootFolder;

    public BrandingUploadService(BrandingStorage storage, @Value("${storage.cloudinary.folder}") String rootFolder) {
        this.storage = storage;
        this.rootFolder = requireFolder(rootFolder);
    }

    /** BRAND-01: the configured Cloudinary root folder, checked once at startup. */
    public static String requireFolder(String folder) {
        if (folder == null || !FOLDER.matcher(folder).matches()) {
            throw new IllegalStateException("storage.cloudinary.folder (env CLOUDINARY_FOLDER) must be 1-64 lower-case letters, "
                    + "digits or '-', starting with a letter or digit");
        }
        return folder;
    }

    /** Slug of the bound tenant. @throws IllegalStateException when no (valid) tenant is bound */
    public static String currentSlug() {
        String slug = TenantContext.getSlug();
        var identity = TenantContext.get();
        if (identity == null || identity.scope() != TenantScope.TENANT || slug == null || !SLUG.matcher(slug).matches()) {
            throw new IllegalStateException("Branding upload requires a resolved tenant");
        }
        return slug;
    }

    /** Folder for the bound tenant. @throws IllegalStateException when no (valid) tenant is bound */
    public String brandingFolder() {
        return rootFolder + "/" + currentSlug() + "/branding";
    }

    /** Fixed public id (no client-controlled characters). */
    public static String publicId(Kind kind, String sectionId) {
        return switch (kind) {
            case LOGO -> "logo";
            case BACKGROUND -> "background";
            case FAVICON -> "favicon";
            case SECTION_IMAGE -> {
                if (sectionId == null || !SECTION_ID.matcher(sectionId).matches()) {
                    throw new IllegalArgumentException("Invalid section id");
                }
                yield "section-" + sectionId;
            }
        };
    }

    /**
     * Pure validation (no network): size, magic bytes, declared-type agreement, dimensions.
     *
     * @param path field path used in error reports, e.g. {@code logo} or {@code image.hero}
     */
    public void validate(Kind kind, BrandingFile file, String path) {
        if (file == null || file.bytes() == null || file.bytes().length == 0) {
            throw bad(path, "FILE_TYPE_NOT_ALLOWED", "file is empty");
        }
        if (file.bytes().length > kind.maxBytes) {
            throw new PayloadTooLargeException(path + " exceeds " + (kind.maxBytes / (1024 * 1024)) + " MB");
        }
        ImageSniffer.Info info = ImageSniffer.sniff(file.bytes());
        if (info == null) {
            throw bad(path, "FILE_TYPE_NOT_ALLOWED", "only PNG, JPEG and WebP images are accepted");
        }
        String declared = file.declaredContentType() == null ? "" : file.declaredContentType().trim().toLowerCase();
        int semi = declared.indexOf(';');
        if (semi >= 0) {
            declared = declared.substring(0, semi).trim();
        }
        if (!declared.equals(info.type().mime)) {
            throw bad(path, "FILE_TYPE_NOT_ALLOWED", "declared content type does not match the file content");
        }
        if (info.width() > MAX_DIMENSION_PX || info.height() > MAX_DIMENSION_PX) {
            throw bad(path, "OUT_OF_RANGE", "image must be at most " + MAX_DIMENSION_PX + "x" + MAX_DIMENSION_PX + " pixels");
        }
        if (kind == Kind.FAVICON) {
            int small = Math.min(info.width(), info.height());
            int large = Math.max(info.width(), info.height());
            if (small < FAVICON_MIN_PX) {
                throw bad(path, "OUT_OF_RANGE", "favicon must be at least " + FAVICON_MIN_PX + "x" + FAVICON_MIN_PX + " pixels");
            }
            if (large > small * FAVICON_MAX_ASPECT) {
                throw bad(path, "OUT_OF_RANGE", "favicon must be square (width and height within 10% of each other)");
            }
        }
    }

    /** A stored asset: its delivery URL and the public id (relative to the branding folder) it was stored under. */
    public record Stored(String url, String name) {
    }

    /**
     * Validates then uploads under a NEW unique public id ({@code logo-<16 hex>}, {@code favicon-<16 hex>},
     * {@code section-<id>-<16 hex>}),
     * returning the secure URL. Never overwrites an existing asset: a stale, conflicting or failed update therefore
     * cannot change what the live theme points at, and the caller may always delete what it just created.
     */
    public Stored upload(Kind kind, String sectionId, BrandingFile file) {
        String path = switch (kind) {
            case LOGO -> "logo";
            case BACKGROUND -> "background";
            case FAVICON -> "favicon";
            case SECTION_IMAGE -> "image." + sectionId;
        };
        String folder = brandingFolder();
        String name = uniquePublicId(kind, sectionId);
        validate(kind, file, path);
        try {
            return new Stored(storage.upload(file.bytes(), folder, name), name);
        } catch (RuntimeException e) {
            // THEME-06 AC3: the remote store may have kept the asset although the call threw (timeout while reading the
            // reply). The id is brand-new and nothing references it, so deleting it is always safe; best effort.
            try {
                storage.delete(folder, name);
            } catch (RuntimeException cleanupFailure) {
                // the original failure is what the caller must see
                e.addSuppressed(cleanupFailure);
            }
            throw e;
        }
    }

    /** {@link #publicId} plus a random 64-bit suffix. */
    static String uniquePublicId(Kind kind, String sectionId) {
        long r = java.util.concurrent.ThreadLocalRandom.current().nextLong();
        return publicId(kind, sectionId) + "-" + String.format("%016x", r);
    }

    /** Best-effort cleanup of an asset this service created. */
    public void delete(String name) {
        storage.delete(brandingFolder(), name);
    }

    private static ThemeValidationException bad(String path, String code, String message) {
        return new ThemeValidationException(List.of(new ThemeFieldError(path, code, message)));
    }
}
