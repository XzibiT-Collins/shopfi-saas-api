package com.app.dto.front_desk.request;

import com.app.enums.FrontDeskPermission;
import jakarta.validation.constraints.NotNull;

import java.util.Set;

public record FrontDeskUserPermissionOverrideUpdateRequest(
        @NotNull Set<FrontDeskPermission> allowedPermissions,
        @NotNull Set<FrontDeskPermission> deniedPermissions
) {
}
