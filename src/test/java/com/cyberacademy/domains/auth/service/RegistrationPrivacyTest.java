package com.cyberacademy.domains.auth.service;

import com.cyberacademy.domains.auth.controller.AuthController;
import com.cyberacademy.domains.auth.model.EmailOtp;
import com.cyberacademy.domains.auth.model.OtpType;
import com.cyberacademy.domains.auth.model.User;
import com.cyberacademy.domains.auth.model.UserStatus;
import com.cyberacademy.domains.auth.repository.EmailOtpRepository;
import com.cyberacademy.domains.auth.repository.RevokedTokenRepository;
import com.cyberacademy.domains.auth.repository.UserRepository;
import com.cyberacademy.security.CurrentUserProvider;
import com.cyberacademy.security.JwtService;
import com.cyberacademy.security.OtpProtectionService;
import com.cyberacademy.security.PasswordService;
import com.cyberacademy.security.PasswordTransportService;
import com.cyberacademy.security.SessionCookies;
import com.cyberacademy.security.SessionService;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class RegistrationPrivacyTest {
    @Test
    void signupIsUniformAndDoesNotModifyExistingAccounts() throws Exception {
        var users = mock(UserRepository.class);
        var otps = mock(EmailOtpRepository.class);
        var limits = mock(RateLimitService.class);
        var mail = mock(EmailService.class);
        var verifier = mock(EmailAddressVerifier.class);
        when(verifier.verify(anyString())).thenReturn(new EmailAddressVerifier.Result(true, null));
        var passwords = mock(PasswordService.class);
        var transport = mock(PasswordTransportService.class);
        var auth = new AuthService(users, otps, mock(RevokedTokenRepository.class), limits, passwords,
                mock(OtpProtectionService.class), mock(JwtService.class), mail, verifier, transport);
        var jobs = new ArrayDeque<Runnable>();
        var controller = new AuthController(auth, mock(PasswordResetService.class), mock(SessionService.class),
                new SessionCookies(true), mock(CurrentUserProvider.class), limits, transport, jobs::add);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();

        User active = user(UserStatus.ACTIVE, true);
        User pending = user(UserStatus.PENDING_VERIFICATION, false);
        when(users.findLockedByEmailIgnoreCase("active@example.com")).thenReturn(Optional.of(active));
        when(users.findLockedByEmailIgnoreCase("pending@example.com")).thenReturn(Optional.of(pending));
        when(users.save(any(User.class))).thenAnswer(invocation -> {
            User user = invocation.getArgument(0);
            user.setId(UUID.randomUUID());
            return user;
        });

        for (String email : new String[]{"new@example.com", "active@example.com", "pending@example.com"}) {
            mvc.perform(post("/auth/register").contentType("application/json")
                            .content("""
                                    {"firstName":"Test","lastName":"Student","email":"%s"}
                                    """.formatted(email)))
                    .andExpect(status().isAccepted())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.message").value("Si necesitas verificar tu correo, recibirás un código."))
                    .andExpect(jsonPath("$.data").doesNotExist());
            verify(limits).check("register:" + email);
        }
        assertEquals(3, jobs.size());
        verifyNoInteractions(mail, otps);
        verify(users, never()).findLockedByEmailIgnoreCase(anyString());

        jobs.forEach(Runnable::run);
        verify(users).save(argThat(u -> "new@example.com".equals(u.getEmail())));
        verify(users, never()).save(same(active));
        verify(users, never()).save(same(pending));
        verify(mail).sendVerificationCode(eq("new@example.com"), eq("Test"), anyString());
        verify(mail).sendVerificationCode(eq("pending@example.com"), eq("Existing"), anyString());
        verify(mail, never()).sendVerificationCode(eq("active@example.com"), anyString(), anyString());
    }

    @Test
    void repeatSignupPreservesCurrentCode() {
        var users = mock(UserRepository.class);
        var otps = mock(EmailOtpRepository.class);
        var mail = mock(EmailService.class);
        var auth = new AuthService(users, otps, mock(RevokedTokenRepository.class), mock(RateLimitService.class),
                mock(PasswordService.class), mock(OtpProtectionService.class), mock(JwtService.class), mail,
                mock(EmailAddressVerifier.class), mock(PasswordTransportService.class));
        var pending = user(UserStatus.PENDING_VERIFICATION, false);
        var code = new EmailOtp();
        code.setExpiresAt(OffsetDateTime.now().plusMinutes(5));
        when(users.findLockedByEmailIgnoreCase("pending@example.com")).thenReturn(Optional.of(pending));
        when(otps.findTopByUserIdAndTypeOrderByCreatedAtDescIdDesc(pending.getId(), OtpType.EMAIL_VERIFICATION))
                .thenReturn(Optional.of(code));
        var request = new com.cyberacademy.domains.auth.dto.RegisterRequest();
        request.setEmail("pending@example.com");
        auth.register(request);
        verifyNoInteractions(mail);
        verify(otps, never()).save(any());
        assertFalse(code.isUsed());
    }

    private static User user(UserStatus status, boolean verified) {
        var user = new User();
        user.setId(UUID.randomUUID());
        user.setStatus(status);
        user.setEmailVerified(verified);
        user.setFirstName("Existing");
        return user;
    }
}
