package com.app.events;

import lombok.Builder;

@Builder
public record CartTimesEvent(
        Long productId
) {}
