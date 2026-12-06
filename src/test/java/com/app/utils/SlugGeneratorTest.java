package com.app.utils;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SlugGeneratorTest {

    @Test
    void generateNormalSlug_Success() {
        assertEquals("test-name", SlugGenerator.generateNormalSlug("Test Name"));
        assertEquals("widget-a-123", SlugGenerator.generateNormalSlug("  Widget A 123  "));
        assertEquals("special-chars", SlugGenerator.generateNormalSlug("Special! @Chars#"));
        assertEquals("multiple-dashes", SlugGenerator.generateNormalSlug("Multiple---Dashes"));
    }

    @Test
    void generateSlug_Success() {
        String name = "Test Widget";
        String slug = SlugGenerator.generateSlug(name);
        
        assertTrue(slug.startsWith("test-widget"));
        assertTrue(slug.length() > "test-widget".length());
        // Should have 8 extra chars (UUID substring)
        assertEquals("test-widget".length() + 8, slug.length()); 
    }
}
