package com.app.interfaces;


public interface JwtUserDetails {
    Long getId();
    String getFullName();
    String getEmail();
    String getRole();
}
