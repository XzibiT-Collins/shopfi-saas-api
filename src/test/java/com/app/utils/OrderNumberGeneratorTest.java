package com.app.utils;

import com.app.repository.OrderNumberClaimRepository;
import com.app.repository.OrderRepository;
import com.app.repository.WalkInOrderRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * ORDNUM-01: one generator for online AND walk-in orders. {@code YYMMDD-XXXX}, the date in Africa/Accra, the suffix 4
 * symbols of the unambiguous 30-symbol alphabet, no prefix; unique within the store across both order types through
 * the shared {@code order_number_claims} table, retried on a collision.
 */
@ExtendWith(MockitoExtension.class)
class OrderNumberGeneratorTest {

    private static final Pattern FORMAT = Pattern.compile("\\d{6}-[23456789ABCDEFGHJKMNPQRSTVWXYZ]{4}");
    /** 2026-12-16 23:30 UTC: still the 16th in Accra (UTC+0) but already the 17th in Kiritimati (UTC+14). */
    private static final Instant LATE_ON_THE_16TH = Instant.parse("2026-12-16T23:30:00Z");

    @Mock private OrderRepository orderRepository;
    @Mock private WalkInOrderRepository walkInOrderRepository;
    @Mock private OrderNumberClaimRepository claims;

    private OrderNumberGenerator generator;

    @BeforeEach
    void setUp() {
        generator = generatorAt(Clock.fixed(LATE_ON_THE_16TH, ZoneId.of("UTC")));
    }

    private OrderNumberGenerator generatorAt(Clock clock) {
        return new OrderNumberGenerator(orderRepository, walkInOrderRepository, claims, clock);
    }

    private void nothingTaken() {
        lenient().when(orderRepository.existsByOrderNumber(anyString())).thenReturn(false);
        lenient().when(walkInOrderRepository.existsByOrderNumber(anyString())).thenReturn(false);
        lenient().when(claims.claim(anyString())).thenReturn(true);
    }

    @Test
    void formatIsShortDateDashFourSymbolsWithNoPrefix() {
        nothingTaken();
        String n = generator.generateOrderNumber();
        assertTrue(FORMAT.matcher(n).matches(), n);
        assertEquals(11, n.length());
        verify(claims).claim(n);
    }

    @Test
    void dateIsTheAccraDateWhateverTheClockZone() {
        nothingTaken();
        assertTrue(generatorAt(Clock.fixed(LATE_ON_THE_16TH, ZoneId.of("Pacific/Kiritimati"))).generateOrderNumber().startsWith("261216-"));
        assertTrue(generatorAt(Clock.fixed(LATE_ON_THE_16TH, ZoneId.of("America/Los_Angeles"))).generateOrderNumber().startsWith("261216-"));
        assertTrue(generatorAt(Clock.fixed(Instant.parse("2026-12-17T00:00:05Z"), ZoneId.of("America/Los_Angeles")))
                .generateOrderNumber().startsWith("261217-"));
        assertTrue(generatorAt(Clock.fixed(Instant.parse("2027-01-05T12:00:00Z"), ZoneId.of("UTC")))
                .generateOrderNumber().startsWith("270105-"));
    }

    @Test
    void suffixUsesOnlyTheUnambiguousAlphabetAndAllOfIt() {
        nothingTaken();
        assertEquals("23456789ABCDEFGHJKMNPQRSTVWXYZ", OrderNumberGenerator.ALPHABET);
        assertEquals(4, OrderNumberGenerator.SUFFIX_LENGTH);
        Set<Character> seen = new HashSet<>();
        for (int i = 0; i < 2000; i++) {
            String suffix = generator.generateOrderNumber().substring(7);
            for (char ch : suffix.toCharArray()) {
                assertTrue(OrderNumberGenerator.ALPHABET.indexOf(ch) >= 0, suffix);
                assertFalse("01ILOU".indexOf(ch) >= 0, suffix);
                seen.add(ch);
            }
        }
        assertEquals(30, seen.size(), "every symbol is drawn: " + seen);
    }

    @Test
    void numberTakenByAnOnlineOrderIsSkippedAndNeverClaimed() {
        when(orderRepository.existsByOrderNumber(anyString())).thenReturn(true, false);
        when(walkInOrderRepository.existsByOrderNumber(anyString())).thenReturn(false);
        when(claims.claim(anyString())).thenReturn(true);
        generator.generateOrderNumber();
        verify(orderRepository, times(2)).existsByOrderNumber(anyString());
        verify(claims, times(1)).claim(anyString());
    }

    @Test
    void numberTakenByAWalkInOrderIsSkippedAndNeverClaimed() {
        when(orderRepository.existsByOrderNumber(anyString())).thenReturn(false);
        when(walkInOrderRepository.existsByOrderNumber(anyString())).thenReturn(true, false);
        when(claims.claim(anyString())).thenReturn(true);
        generator.generateOrderNumber();
        verify(walkInOrderRepository, times(2)).existsByOrderNumber(anyString());
        verify(claims, times(1)).claim(anyString());
    }

    @Test
    void lostClaimRaceRetriesWithAnotherCandidate() {
        when(orderRepository.existsByOrderNumber(anyString())).thenReturn(false);
        when(walkInOrderRepository.existsByOrderNumber(anyString())).thenReturn(false);
        when(claims.claim(anyString())).thenReturn(false, false, true);
        assertNotNull(generator.generateOrderNumber());
        verify(claims, times(3)).claim(anyString());
    }

    @Test
    void sharedClaimsKeepEveryNumberUniqueEvenWhenTheShortSuffixCollides() {
        // the claims table is shared by both order types: model it with a set, and draw far more numbers on one day than
        // the 4-symbol suffix can give without collisions (birthday bound), so retries really happen
        when(orderRepository.existsByOrderNumber(anyString())).thenReturn(false);
        when(walkInOrderRepository.existsByOrderNumber(anyString())).thenReturn(false);
        Set<String> claimed = new HashSet<>();
        when(claims.claim(anyString())).thenAnswer(inv -> claimed.add(inv.getArgument(0)));
        Set<String> issued = new HashSet<>();
        for (int i = 0; i < 5000; i++) {
            assertTrue(issued.add(generator.generateOrderNumber()));
        }
        assertEquals(issued, claimed);
    }

    @Test
    void givesUpAfterTenTakenCandidates() {
        assertEquals(10, OrderNumberGenerator.MAX_ATTEMPTS);
        when(orderRepository.existsByOrderNumber(anyString())).thenReturn(true);
        assertThrows(IllegalStateException.class, () -> generator.generateOrderNumber());
        verify(orderRepository, times(10)).existsByOrderNumber(anyString());
        verifyNoInteractions(claims);
    }

    @Test
    void givesUpAfterTenLostClaims() {
        when(orderRepository.existsByOrderNumber(anyString())).thenReturn(false);
        when(walkInOrderRepository.existsByOrderNumber(anyString())).thenReturn(false);
        when(claims.claim(anyString())).thenReturn(false);
        assertThrows(IllegalStateException.class, () -> generator.generateOrderNumber());
        verify(claims, times(10)).claim(anyString());
    }
}
