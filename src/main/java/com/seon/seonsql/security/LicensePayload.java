package com.seon.seonsql.security;

import java.time.LocalDate;

public record LicensePayload(String subject, LocalDate expiresAt, LocalDate issuedAt) {
    public boolean isExpired(LocalDate today) {
        return expiresAt != null && today.isAfter(expiresAt);
    }
}
