package com.app.mapper;

import com.app.dto.auth.request.RegistrationRequest;
import com.app.enums.AuthProvider;
import com.app.enums.UserRole;
import com.app.model.Profile;
import com.app.model.User;

public class UserMapper {
    private UserMapper(){
        throw new IllegalStateException("Utility Class");
    }

    public static User toUser(RegistrationRequest request){
        Profile newProfile = Profile.builder().build();
        return User.builder()
                .email(request.email().strip().toLowerCase())
                .fullName(request.fullName())
                .roles(UserRole.CUSTOMER)
                .authProvider(AuthProvider.LOCAL)
                .isActive(false)
                .emailVerified(false)
                .profile(newProfile)
                .build();
    }
}
