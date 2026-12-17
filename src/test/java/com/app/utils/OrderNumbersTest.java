package com.app.utils;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** ORDNUM-01: order numbers typed by a person (admin search, walk-in find, receipt lookup). */
class OrderNumbersTest {

    @Test
    void newFormatIsUppercasedAndTheDashIsOptional() {
        assertEquals("261217-4K7Q", OrderNumbers.normalizeLookup("261217-4K7Q"));
        assertEquals("261217-4K7Q", OrderNumbers.normalizeLookup("261217-4k7q"));
        assertEquals("261217-4K7Q", OrderNumbers.normalizeLookup("2612174k7q"));
        assertEquals("261217-4K7Q", OrderNumbers.normalizeLookup("  2612174K7Q \t"));
    }

    @Test
    void oldFormatsAreMatchedAsTypedOnlyUppercased() {
        assertEquals("PB-20261217-K7M2QX9P4R", OrderNumbers.normalizeLookup("pb-20261217-k7m2qx9p4r"));
        assertEquals("WLK-20261217103522-3F9A1B2C", OrderNumbers.normalizeLookup(" wlk-20261217103522-3f9a1b2c "));
        assertEquals("PB-20260101-AB12C", OrderNumbers.normalizeLookup("PB-20260101-AB12C"));
    }

    @Test
    void anythingElseIsOnlyTrimmedAndUppercased() {
        assertEquals("", OrderNumbers.normalizeLookup(null));
        assertEquals("", OrderNumbers.normalizeLookup("   "));
        assertEquals("26121-74K7Q", OrderNumbers.normalizeLookup("26121-74k7q"));
        assertEquals("2612174K7Q1", OrderNumbers.normalizeLookup("2612174k7q1"));
        assertEquals("261217_4K7Q", OrderNumbers.normalizeLookup("261217_4k7q"));
        assertEquals("ORD-DOES-NOT-EXIST", OrderNumbers.normalizeLookup("ord-does-not-exist"));
    }

    @Test
    void aSearchTermGetsTheDashedFormAsAnExtraAlternativeOnly() {
        assertEquals(Optional.of("261217-4K7Q"), OrderNumbers.dashedAlternative("2612174k7q"));
        assertEquals(Optional.of("261217-4K7Q"), OrderNumbers.dashedAlternative(" 2612174K7Q "));
        // a 10-digit phone number also gets one, which is why it is an extra alternative and never replaces the term
        assertEquals(Optional.of("020000-0000"), OrderNumbers.dashedAlternative("0200000000"));
        assertEquals(Optional.empty(), OrderNumbers.dashedAlternative("261217-4K7Q"));
        assertEquals(Optional.empty(), OrderNumbers.dashedAlternative("Ama"));
        assertEquals(Optional.empty(), OrderNumbers.dashedAlternative("pb-20261217-k7m2qx9p4r"));
        assertEquals(Optional.empty(), OrderNumbers.dashedAlternative(null));
    }
}
