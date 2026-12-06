package com.app.events;

import lombok.Builder;

@Builder
public record ViewCountEvent(
        Long productId
) {}
