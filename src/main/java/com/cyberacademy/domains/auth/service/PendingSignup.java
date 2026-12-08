package com.cyberacademy.domains.auth.service;

import com.cyberacademy.domains.auth.model.User;
import com.cyberacademy.domains.auth.model.UserRole;
import com.cyberacademy.domains.auth.model.UserStatus;
import java.time.Duration;
import java.time.OffsetDateTime;

final class PendingSignup {
    static final Duration LIFETIME = Duration.ofMinutes(15);

    private PendingSignup() {}

    static boolean isUnverifiedStudent(User user) {
        return user.getRole() == UserRole.STUDENT
                && user.getStatus() == UserStatus.PENDING_VERIFICATION
                && !user.isEmailVerified() && user.getEmailVerifiedAt() == null
                && user.getGoogleSubject() == null;
    }

    static OffsetDateTime deadline(User user) {
        return user.getCreatedAt().plus(LIFETIME);
    }

    static boolean isOpen(User user, OffsetDateTime now) {
        return isUnverifiedStudent(user) && deadline(user).isAfter(now);
    }
}
