package com.app.dto.discount.response;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/**
 * MEDIA-01 (owner item 10): the shop-wide discount in force right now, as the storefront banner shows it. Only what a
 * shopper may see: no id, no on/off switch, no status. {@code label} is the owner's name for it (null when not set);
 * {@code startAt} / {@code endAt} are UTC instants with an explicit offset ("...Z").
 */
public record PublicShopDiscountResponse(
        String label,
        BigDecimal discountPercentage,
        OffsetDateTime startAt,
        OffsetDateTime endAt
) {
}
