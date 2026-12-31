package com.kaoyan.studio.security;

import lombok.Getter;
import org.jspecify.annotations.NonNull;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

import java.util.List;

@Getter
public class StudioPrincipal implements UserDetails {
    private final String uid;
    private final String username;
    private final String displayName;
    private final String password;
    private final boolean enabled;
    private final boolean mustChange;
    private final List<GrantedAuthority> authorities;

    public StudioPrincipal(String uid, String username, String displayName, String password, boolean enabled, List<String> perms) {
        this(uid, username, displayName, password, enabled, false, perms);
    }

    public StudioPrincipal(String uid, String username, String displayName, String password, boolean enabled, boolean mustChange, List<String> perms) {
        this.uid = uid;
        this.username = username;
        this.displayName = displayName;
        this.password = password;
        this.enabled = enabled;
        this.mustChange = mustChange;
        this.authorities = perms.stream().map(SimpleGrantedAuthority::new).map(a -> (GrantedAuthority) a).toList();
    }

    @Override public String getPassword() { return password; }
    @Override public @NonNull String getUsername() { return username; }
    @Override public boolean isAccountNonExpired() {
        return UserDetails.super.isAccountNonExpired();
    }
    @Override public boolean isAccountNonLocked() {
        return UserDetails.super.isAccountNonLocked();
    }
    @Override public boolean isCredentialsNonExpired() {
        return UserDetails.super.isCredentialsNonExpired();
    }
    @Override public boolean isEnabled() { return enabled; }
}
