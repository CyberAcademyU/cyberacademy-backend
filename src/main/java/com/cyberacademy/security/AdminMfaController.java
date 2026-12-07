package com.cyberacademy.security;

import com.cyberacademy.common.ApiResponse;
import com.cyberacademy.domains.auth.dto.SealedSecret;
import com.cyberacademy.domains.auth.service.RateLimitService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/auth/admin-mfa")
public class AdminMfaController {
    private final AdminMfaService mfa;
    private final SessionService sessions;
    private final CurrentUserProvider users;
    private final RateLimitService limits;
    private final PasswordTransportService transport;
    private final PasswordService passwords;

    public AdminMfaController(AdminMfaService mfa, SessionService sessions, CurrentUserProvider users,
            RateLimitService limits, PasswordTransportService transport, PasswordService passwords) {
        this.mfa = mfa;
        this.sessions = sessions;
        this.users = users;
        this.limits = limits;
        this.transport = transport;
        this.passwords = passwords;
    }

    public record Start(@Size(max = 128) String currentPassword, SealedSecret sealedCurrentPassword) {
        @Override public String toString() { return "Start[REDACTED]"; }
    }

    public record Code(@NotBlank @Size(max = 40) String code) {
        @Override public String toString() { return "Code[REDACTED]"; }
    }

    @GetMapping("/status")
    public ApiResponse<AdminMfaService.State> status(HttpServletRequest request) {
        return ApiResponse.ok("Estado de verificación", mfa.status(users.requireCurrentUser(), session(request)));
    }

    @PostMapping("/enroll")
    public ApiResponse<AdminMfaService.Setup> enroll(@Valid @RequestBody Start body, HttpServletRequest request) {
        var user = users.requireCurrentUser();
        var session = session(request);
        if (!mfa.status(user, session).canEnroll()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "El alta del autenticador no está disponible.");
        }
        limits.check("admin-mfa-enroll:" + user.getId());
        String password = transport.resolve(body.currentPassword, body.sealedCurrentPassword);
        if (password == null || password.isEmpty() || password.length() > PasswordTransportService.MAX_PASSWORD_LENGTH
                || !passwords.verifyPassword(password, user.getPasswordHash())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "La contraseña actual no es correcta.");
        }
        return ApiResponse.ok("Configura el autenticador", mfa.start(user, session));
    }

    @PostMapping("/confirm")
    public ApiResponse<AdminMfaService.Enrollment> confirm(@Valid @RequestBody Code body, HttpServletRequest request) {
        var user = users.requireCurrentUser();
        limits.check("admin-mfa-confirm:" + user.getId());
        return ApiResponse.ok("Autenticador configurado", mfa.confirm(user, session(request), body.code));
    }

    @PostMapping("/verify")
    public ApiResponse<Void> verify(@Valid @RequestBody Code body, HttpServletRequest request) {
        var user = users.requireCurrentUser();
        limits.check("admin-mfa-verify:" + user.getId());
        mfa.verify(user, session(request), body.code);
        return ApiResponse.ok("Segundo factor verificado", null);
    }

    private SessionService.Status session(HttpServletRequest request) {
        return sessions.status(SessionCookies.read(request, SessionCookies.ACCESS));
    }
}
