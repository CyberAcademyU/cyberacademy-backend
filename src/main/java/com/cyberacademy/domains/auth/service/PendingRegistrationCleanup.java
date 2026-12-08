package com.cyberacademy.domains.auth.service;

import com.cyberacademy.domains.auth.model.UserStatus;
import com.cyberacademy.domains.auth.model.UserRole;
import org.springframework.beans.factory.annotation.Autowired;
import com.cyberacademy.domains.auth.repository.UserRepository;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.OffsetDateTime;

@Service
public class PendingRegistrationCleanup {
    private final UserRepository users;
    private final Clock clock;

    @Autowired
    public PendingRegistrationCleanup(UserRepository users) {
        this(users, Clock.systemUTC());
    }

    PendingRegistrationCleanup(UserRepository users, Clock clock) {
        this.users = users;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${app.pending-registration-cleanup-ms:60000}")
    @Transactional
    public void deleteExpiredRegistrations() {
        users.deleteExpiredPending(UserStatus.PENDING_VERIFICATION, UserRole.STUDENT,
                OffsetDateTime.now(clock).minus(PendingSignup.LIFETIME));
    }
}
