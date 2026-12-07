package com.app.service.interfaces;

import com.app.enums.FrontDeskPermission;
import com.app.model.User;

import java.util.Set;

public interface FrontDeskAccessService {
    Set<FrontDeskPermission> getEffectivePermissions(User user);

    boolean hasPermission(User user, FrontDeskPermission permission);

    User requireAccess(FrontDeskPermission permission);
}
