package com.cyberacademy.domains.auth.service;

import com.cyberacademy.domains.auth.dto.RegisterRequest;
import com.cyberacademy.domains.auth.dto.ResendOtpRequest;
import com.cyberacademy.domains.auth.dto.VerifyOtpRequest;
import com.cyberacademy.domains.auth.model.*;
import com.cyberacademy.domains.auth.repository.*;
import com.cyberacademy.security.*;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PendingRegistrationExpiryTest {
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-12-08T05:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW.toInstant(), NOW.getOffset());
    private static final String EMAIL = "pending@example.com";

    private final UserRepository users = mock(UserRepository.class);
    private final EmailOtpRepository otps = mock(EmailOtpRepository.class);
    private final PasswordService passwords = mock(PasswordService.class);
    private final OtpProtectionService protection = mock(OtpProtectionService.class);
    private final EmailService email = mock(EmailService.class);
    private final AuthService auth = new AuthService(users, otps, mock(RevokedTokenRepository.class),
            mock(RateLimitService.class), passwords, protection, mock(JwtService.class), email,
            mock(EmailAddressVerifier.class), mock(PasswordTransportService.class), CLOCK);

    @Test void oldSignupCannotBeVerifiedAtExactlyFifteenMinutesEvenWithUnexpiredCode() {
        var pending = pendingAt(NOW.minusMinutes(15));
        var otp = codeFor(pending);
        assertFalse(auth.verifyOtp(verification()).isSuccess());
        verifyNoInteractions(otps, protection);
        assertFalse(otp.isUsed());
        assertEquals(UserStatus.PENDING_VERIFICATION, pending.getStatus());
    }

    @Test void codeStillWorksOneMillisecondBeforeTheDeadline() {
        var pending = pendingAt(NOW.minusMinutes(15).plusNanos(1_000_000));
        var otp = codeFor(pending);
        when(protection.matches(pending.getId(), "123456", "protected")).thenReturn(true);

        assertTrue(auth.verifyOtp(verification()).isSuccess());
        assertTrue(otp.isUsed());
        assertTrue(pending.isEmailVerified());
        assertEquals(UserStatus.ACTIVE, pending.getStatus());
    }

    @Test void resendUsesOriginalDeadlineAndDoesNotExtendIt() {
        pendingAt(NOW.minusMinutes(14));
        var resend = new ResendOtpRequest();
        resend.setEmail(EMAIL);

        assertTrue(auth.resendOtp(resend).isSuccess());
        var captured = ArgumentCaptor.forClass(EmailOtp.class);
        verify(otps).save(captured.capture());
        assertEquals(NOW.plusMinutes(1), captured.getValue().getExpiresAt());
        verify(email).sendVerificationCode(eq(EMAIL), anyString(), anyString());
    }

    @Test void expiredResendRemainsNeutralButDoesNotSend() {
        pendingAt(NOW.minusMinutes(15));
        var resend = new ResendOtpRequest();
        resend.setEmail(EMAIL);
        assertTrue(auth.resendOtp(resend).isSuccess());
        verifyNoInteractions(otps, email);
    }

    @Test void signupCanStartOverImmediatelyAtDeadlineBeforeScheduledCleanup() {
        var expired = pendingAt(NOW.minusMinutes(15));
        when(users.save(any(User.class))).thenAnswer(invocation -> {
            User fresh = invocation.getArgument(0);
            fresh.setId(UUID.randomUUID());
            ReflectionTestUtils.setField(fresh, "createdAt", NOW);
            return fresh;
        });

        auth.register(registration());

        var order = inOrder(users, otps, email);
        order.verify(users).delete(expired);
        order.verify(users).flush();
        order.verify(users).save(argThat(fresh -> fresh != expired && fresh.getEmail().equals(EMAIL)
                && fresh.getRole() == UserRole.STUDENT && fresh.getStatus() == UserStatus.PENDING_VERIFICATION));
        order.verify(otps).save(argThat(otp -> !expired.getId().equals(otp.getUserId())
                && NOW.plusMinutes(15).equals(otp.getExpiresAt())));
        order.verify(email).sendVerificationCode(eq(EMAIL), eq("Nuevo"), anyString());
    }

    @Test void pendingAdminGoogleAndPreviouslyVerifiedAccountsAreNotReplaced() {
        var other = pendingAt(NOW.minusDays(1));
        other.setRole(UserRole.ADMIN);
        auth.register(registration());
        other.setRole(UserRole.STUDENT);
        other.setGoogleSubject("linked");
        auth.register(registration());
        other.setGoogleSubject(null);
        other.setEmailVerifiedAt(NOW.minusDays(1));
        auth.register(registration());
        other.setEmailVerifiedAt(null);
        other.setEmailVerified(true);
        auth.register(registration());

        verify(users, never()).delete(any(User.class));
        verify(users, never()).save(any(User.class));
        verifyNoInteractions(otps, email);
    }

    @Test void schedulerTargetsOnlyPendingStudentsAtOrBeforeFifteenMinuteCutoff() {
        new PendingRegistrationCleanup(users, CLOCK).deleteExpiredRegistrations();
        verify(users).deleteExpiredPending(UserStatus.PENDING_VERIFICATION, UserRole.STUDENT, NOW.minusMinutes(15));
    }

    private User pendingAt(OffsetDateTime start) {
        var pending = new User();
        pending.setId(UUID.randomUUID());
        pending.setFirstName("Estudiante");
        ReflectionTestUtils.setField(pending, "createdAt", start);
        when(users.findLockedByEmailIgnoreCase(EMAIL)).thenReturn(Optional.of(pending));
        return pending;
    }

    private EmailOtp codeFor(User user) {
        var otp = new EmailOtp();
        otp.setOtpHash("protected");
        otp.setExpiresAt(NOW.plusMinutes(1));
        when(otps.findTopByUserIdAndTypeOrderByCreatedAtDescIdDesc(user.getId(), OtpType.EMAIL_VERIFICATION))
                .thenReturn(Optional.of(otp));
        return otp;
    }

    private static VerifyOtpRequest verification() {
        var request = new VerifyOtpRequest();
        request.setEmail(EMAIL);
        request.setOtpCode("123456");
        request.setPassword("test-password");
        return request;
    }

    private static RegisterRequest registration() {
        var request = new RegisterRequest();
        request.setEmail(EMAIL);
        request.setFirstName("Nuevo");
        request.setLastName("Registro");
        return request;
    }
}
