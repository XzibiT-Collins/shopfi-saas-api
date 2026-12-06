package com.app.dto.analytics;

public record MiniStatResponse(
        String label,
        String value,
        String trend,
        boolean isUp
) {}
