package com.cyberacademy.domains.auth.controller;

import com.cyberacademy.common.ApiResponse;
import com.cyberacademy.domains.auth.dto.*;
import com.cyberacademy.domains.auth.service.AuthService;
import com.cyberacademy.domains.auth.service.PasswordResetService;
import com.cyberacademy.domains.auth.service.RateLimitService;
import com.cyberacademy.security.CurrentUserProvider;
import com.cyberacademy.security.PasswordTransportService;
import com.cyberacademy.security.SessionCookies;
import com.cyberacademy.security.SessionService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

@RestController
@RequestMapping("/auth")
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);
    private static final String SIGNUP_ACCEPTED = "Si necesitas verificar tu correo, recibirás un código.";
    private final Executor registrationExecutor;

    private final AuthService authService;
    private final PasswordResetService passwordResetService;
    private final SessionService sessions;
    private final SessionCookies cookies;
    private final CurrentUserProvider currentUser;
    private final RateLimitService rateLimit;
    private final PasswordTransportService passwordTransport;

    public AuthController(AuthService authService, PasswordResetService passwordResetService,
                          SessionService sessions, SessionCookies cookies, CurrentUserProvider currentUser,
                          RateLimitService rateLimit, PasswordTransportService passwordTransport,
                          @Qualifier("registrationExecutor") Executor registrationExecutor) {
        this.registrationExecutor = registrationExecutor;
        this.authService = authService;
        this.passwordResetService = passwordResetService;
        this.sessions = sessions;
        this.cookies = cookies;
        this.currentUser = currentUser;
        this.rateLimit = rateLimit;
        this.passwordTransport = passwordTransport;
    }

    @PostMapping("/password-reset/request")
    public ResponseEntity<ApiResponse<Void>> requestPasswordReset(@Valid @RequestBody PasswordResetRequest request) {
        passwordResetService.request(request.email());
        return ResponseEntity.ok(ApiResponse.ok("Si la cuenta existe, recibirás un código de recuperación.", null));
    }

    @PostMapping("/password-reset/confirm")
    public ResponseEntity<ApiResponse<Void>> confirmPasswordReset(@Valid @RequestBody PasswordResetConfirmRequest request) {
        if (!passwordResetService.confirm(request.email(), request.code(), request.newPassword(), request.sealedNewPassword())) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Código inválido o vencido. Solicita uno nuevo."));
        }
        return ResponseEntity.ok(ApiResponse.ok("Contraseña actualizada correctamente.", null));
    }

    /**
     * Clave pública con la que el navegador cifra las contraseñas. Es pública y
     * determinista: no cambia entre reinicios ni instancias.
     */
    @GetMapping("/encryption-key")
    public ResponseEntity<ApiResponse<PasswordTransportService.PublicInfo>> encryptionKey() {
        return ResponseEntity.ok(ApiResponse.ok("Clave de transporte disponible", passwordTransport.publicInfo()));
    }

    @PostMapping("/register")
    public ResponseEntity<ApiResponse<String>> register(@Valid @RequestBody RegisterRequest request) {
        return acceptSignup("register", request.getEmail(), () -> authService.register(request));
    }

    @PostMapping("/verify-otp")
    public ResponseEntity<ApiResponse<String>> verifyOtp(@Valid @RequestBody VerifyOtpRequest request) {
        ApiResponse<String> response = authService.verifyOtp(request);
        if (!response.isSuccess()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
        }
        return ResponseEntity.ok(response);
    }

    @PostMapping("/resend-otp")
    public ResponseEntity<ApiResponse<String>> resendOtp(@Valid @RequestBody ResendOtpRequest request) {
        return acceptSignup("resend-otp", request.getEmail(), () -> authService.resendOtp(request));
    }

    private ResponseEntity<ApiResponse<String>> acceptSignup(String operation, String email, Runnable work) {
        var validation = authService.validateSignupRequest(operation, email);
        if (!validation.valid()) {
            return ResponseEntity.badRequest().body(ApiResponse.error(validation.message()));
        }
        try {
            registrationExecutor.execute(() -> {
                try {
                    work.run();
                } catch (RuntimeException ex) {
                    // Avoid logging addresses, OTPs or provider exception messages.
                    log.warn("Falló una solicitud de verificación ({}).", ex.getClass().getSimpleName());
                }
            });
        } catch (RejectedExecutionException ex) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(ApiResponse.error("No se pudo aceptar la solicitud. Intenta más tarde."));
        }
        return ResponseEntity.accepted().body(ApiResponse.ok(SIGNUP_ACCEPTED, null));
    }

    @PostMapping("/login")
    public ResponseEntity<ApiResponse<AuthResponse>> login(@Valid @RequestBody LoginRequest request,
                                                          HttpServletResponse httpResponse) {
        ApiResponse<AuthResponse> response = authService.login(request);
        if (!response.isSuccess()) {
            if (response.getMessage().contains("verificar tu correo")) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN).body(response);
            }
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(response);
        }
        cookies.write(httpResponse, sessions.create(response.getData().getUser().getId()));
        return ResponseEntity.ok(response);
    }

    @GetMapping("/me")
    public ResponseEntity<ApiResponse<AuthResponse>> me() {
        var user = currentUser.requireCurrentUser();
        var summary = new AuthResponse.UserSummary(user.getId(), user.getFirstName(), user.getLastName(),
                user.getEmail(), user.getRole().name());
        return ResponseEntity.ok(ApiResponse.ok("Sesión activa", new AuthResponse(summary)));
    }

    @PostMapping("/refresh")
    public ResponseEntity<ApiResponse<Void>> refresh(HttpServletRequest request, HttpServletResponse response) {
        String token = SessionCookies.read(request, SessionCookies.REFRESH);
        // Sin cookie no hay nada que comprobar ni que proteger. Antes todos los visitantes
        // anónimos compartían la clave "refresh:missing" (5 intentos/15 min en todo el sitio)
        // y también gastaban el límite por IP de quienes sí tienen sesión.
        if (token == null || token.isBlank()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(ApiResponse.error("Sesión no válida"));
        }
        rateLimit.check("refresh:" + SessionService.hash(token));
        var tokens = sessions.rotate(token);
        if (tokens == null) {
            cookies.clear(response);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(ApiResponse.error("Sesión no válida"));
        }
        cookies.write(response, tokens);
        return ResponseEntity.ok(ApiResponse.ok("Sesión renovada", null));
    }

    // La ruta anidada recibe el refresh incluso si el access ya expiró.
    public record LogoutRequest(UUID sessionId) {}
    @PostMapping({"/logout", "/refresh/logout"})
    public ResponseEntity<ApiResponse<Void>> logout(HttpServletRequest request, HttpServletResponse response,
                                                   @RequestBody(required = false) LogoutRequest body) {
        if (body != null && body.sessionId() != null) {
            boolean revoked = sessions.revokeExpected(SessionCookies.read(request, SessionCookies.ACCESS), body.sessionId());
            revoked |= sessions.revokeExpected(SessionCookies.read(request, SessionCookies.REFRESH), body.sessionId());
            if (revoked) cookies.clear(response);
            return ResponseEntity.ok(ApiResponse.ok("Sesión cerrada correctamente", null));
        }
        sessions.revoke(SessionCookies.read(request, SessionCookies.ACCESS));
        sessions.revoke(SessionCookies.read(request, SessionCookies.REFRESH));
        cookies.clear(response);
        return ResponseEntity.ok(ApiResponse.ok("Sesión cerrada correctamente", null));
    }
}
