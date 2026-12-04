package com.example.perfume_budget.dto.auth.response;

import com.example.perfume_budget.enums.FrontDeskPermission;
import com.example.perfume_budget.enums.UserRole;
import lombok.Builder;

import java.util.Set;

/**
 * The signed-in tenant user ({@code GET /auth/me}, and {@code data.auth} of login). RECEIPT-02: {@code shopName} is the
 * registered name of the shop the request resolved to ({@code master.tenants.display_name}); {@code null} only when no
 * tenant is bound (never the case on the tenant routes, which reject such requests). See docs/api/auth-me.md.
 */
@Builder
public record AuthResponse(
        long id,
        String email,
        String fullName,
        String profilePicture,
        UserRole role,
        Set<FrontDeskPermission> permissions,
        String shopName
) {}
