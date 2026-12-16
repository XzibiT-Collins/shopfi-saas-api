package com.app.catalog;

import com.app.exception.BadRequestException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** MEDIA-01: category names are stored as typed: one line, trimmed, whitespace collapsed, case kept. */
class CategoryNamesTest {

    @Test
    void keepsTheCase_trimsAndCollapsesWhitespace() {
        assertThat(CategoryNames.normalise("  Men's   Shoes ")).isEqualTo("Men's Shoes");
        assertThat(CategoryNames.normalise("iPhone\tcases\nand more")).isEqualTo("iPhone cases and more");
        assertThat(CategoryNames.normalise("SALE")).isEqualTo("SALE");
        assertThat(CategoryNames.normalise("Zero​width")).isEqualTo("Zerowidth");
    }

    @Test
    void blankOrInvisibleOnlyIs400_andOver255Is400() {
        assertThatThrownBy(() -> CategoryNames.normalise("   ")).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> CategoryNames.normalise("​⁠")).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> CategoryNames.normalise(null)).isInstanceOf(BadRequestException.class);
        assertThat(CategoryNames.normalise("a".repeat(255))).hasSize(255);
        assertThatThrownBy(() -> CategoryNames.normalise("a".repeat(256)))
                .isInstanceOf(BadRequestException.class).hasMessage(CategoryNames.TOO_LONG);
    }
}
