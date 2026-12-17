package com.app.utils;

import com.app.repository.OrderNumberClaimRepository;
import com.app.repository.OrderRepository;
import com.app.repository.WalkInOrderRepository;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * Order numbers of online AND walk-in orders (ORDNUM-01): {@code YYMMDD-XXXX}, e.g. {@code 261217-4K7Q}. The date is
 * the store's day in Africa/Accra; the suffix is 4 symbols of a 30-symbol unambiguous alphabet drawn from a
 * {@link SecureRandom} (810,000 numbers per store per day). Older numbers ({@code PB-yyyyMMdd-<10>} online,
 * {@code WLK-yyyyMMddHHmmss-<8 hex>} walk-in) keep working: lookups only compare the stored string.
 *
 * <p>Unique within a store across both order types: a candidate is rejected when an online or a walk-in order already
 * has it, and is claimed atomically in the store's one {@code order_number_claims} table ({@code INSERT ... ON CONFLICT
 * DO NOTHING}, which never poisons the caller's transaction), so two concurrent checkouts or sales can never both take
 * it. The claim lives in the caller's transaction, so a rolled-back order frees its number. The UNIQUE constraints on
 * {@code orders.order_number} and {@code walk_in_orders.order_number} stay as the last backstop. Up to
 * {@link #MAX_ATTEMPTS} candidates are tried.
 */
@Component
public class OrderNumberGenerator {
    static final ZoneId STORE_ZONE = ZoneId.of("Africa/Accra");
    static final int SUFFIX_LENGTH = 4;
    /** No 0/O/1/I/L/U (30 symbols): unambiguous when read out or typed. */
    static final String ALPHABET = "23456789ABCDEFGHJKMNPQRSTVWXYZ";
    static final int MAX_ATTEMPTS = 10;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyMMdd");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final OrderRepository orderRepository;
    private final WalkInOrderRepository walkInOrderRepository;
    private final OrderNumberClaimRepository claimRepository;
    private final Clock clock;

    public OrderNumberGenerator(OrderRepository orderRepository, WalkInOrderRepository walkInOrderRepository,
                                OrderNumberClaimRepository claimRepository, Clock clock) {
        this.orderRepository = orderRepository;
        this.walkInOrderRepository = walkInOrderRepository;
        this.claimRepository = claimRepository;
        this.clock = clock;
    }

    /** Must run inside the transaction that saves the order, so the claim commits or rolls back with it. */
    public String generateOrderNumber() {
        String datePart = LocalDate.now(clock.withZone(STORE_ZONE)).format(DATE);
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            String orderNumber = datePart + "-" + randomSuffix();
            if (orderRepository.existsByOrderNumber(orderNumber) || walkInOrderRepository.existsByOrderNumber(orderNumber)) {
                continue;
            }
            if (claimRepository.claim(orderNumber)) {
                return orderNumber;
            }
        }
        throw new IllegalStateException("Failed to generate unique order number after " + MAX_ATTEMPTS + " attempts");
    }

    private static String randomSuffix() {
        StringBuilder suffix = new StringBuilder(SUFFIX_LENGTH);
        for (int i = 0; i < SUFFIX_LENGTH; i++) {
            suffix.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return suffix.toString();
    }
}
