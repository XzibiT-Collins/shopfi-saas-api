package com.app.platform.dto;

import com.app.platform.dto.SlugAvailabilityResponse.Reason;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** SLUG-01: the four shapes the frontend accepts are the only ones that can be built, and reason null is always serialised. */
class SlugAvailabilityResponseTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void theFourShapes_serialiseExactly() throws Exception {
        assertThat(mapper.writeValueAsString(SlugAvailabilityResponse.free("acme")))
                .isEqualTo("{\"slug\":\"acme\",\"available\":true,\"reason\":null}");
        assertThat(mapper.writeValueAsString(SlugAvailabilityResponse.taken("acme")))
                .isEqualTo("{\"slug\":\"acme\",\"available\":false,\"reason\":\"TAKEN\"}");
        assertThat(mapper.writeValueAsString(SlugAvailabilityResponse.reserved("admin")))
                .isEqualTo("{\"slug\":\"admin\",\"available\":false,\"reason\":\"RESERVED\"}");
        assertThat(mapper.writeValueAsString(SlugAvailabilityResponse.invalid()))
                .isEqualTo("{\"slug\":null,\"available\":false,\"reason\":\"INVALID\"}");
    }

    @Test
    void everyOtherCombination_isRefused() {
        assertThatThrownBy(() -> new SlugAvailabilityResponse("acme", true, Reason.TAKEN)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SlugAvailabilityResponse("acme", false, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SlugAvailabilityResponse(null, true, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SlugAvailabilityResponse(null, false, Reason.TAKEN)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SlugAvailabilityResponse("acme", false, Reason.INVALID)).isInstanceOf(IllegalArgumentException.class);
    }
}
