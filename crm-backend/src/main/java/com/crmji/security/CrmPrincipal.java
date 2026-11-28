package com.crmji.security;

import com.crmji.shared.ApiException;
import java.util.Set;
import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/** The authenticated CRM user: identity from the validated token, tenant and permissions from server-side membership. */
public record CrmPrincipal(UUID userId, UUID tenantId, UUID subject, String email, String name, Set<String> permissions) {
    /** The single permission of a customer-portal identity; no CRM role ever contains it. */
    public static final String PORTAL = "portal.access";
    public boolean isPortal() { return permissions.contains(PORTAL); }
    public boolean has(String permission) { return permissions.contains(permission); }

    public static CrmPrincipal current() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        return a != null && a.getPrincipal() instanceof CrmPrincipal p ? p : null;
    }
    public static CrmPrincipal require() {
        CrmPrincipal p = current();
        if (p == null) throw new ApiException(401, "UNAUTHENTICATED", "Authentication required");
        return p;
    }
    public void need(String permission) {
        if (permission != null && !has(permission)) throw new org.springframework.security.access.AccessDeniedException("Missing permission " + permission);
    }
}
