package com.crmji.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("crm.auth")
public record AuthProperties(String mode, String issuer, String jwtSecret, int accessTtlMinutes, int refreshTtlDays,
                             int inviteTtlDays, String oidcIssuerUri) {
    public boolean local() { return !"oidc".equalsIgnoreCase(mode); }
}
