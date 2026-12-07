package com.app.mapper;

import com.app.dto.auth.request.RegistrationRequest;
import com.app.enums.AuthProvider;
import com.app.enums.UserRole;
import com.app.model.User;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class UserMapperTest {

    @Test
    void toUser_Success() {
        RegistrationRequest request = new RegistrationRequest("test@test.com", "John Doe", "password", "password");

        User user = UserMapper.toUser(request);

        assertNotNull(user);
        assertEquals("test@test.com", user.getEmail());
        assertEquals(UserRole.CUSTOMER, user.getRoles());
        assertEquals(AuthProvider.LOCAL, user.getAuthProvider());
        assertFalse(user.isActive());
    }

    @Test
    void toUser_NullInput_ThrowsException() {
        assertThrows(NullPointerException.class, () -> UserMapper.toUser(null));
    }
}
