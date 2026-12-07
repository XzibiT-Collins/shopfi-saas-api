package com.app.dto.walk_in.request;

public record WalkInCustomerRequest(
        String name,
        String phone,
        String email
) {
}
