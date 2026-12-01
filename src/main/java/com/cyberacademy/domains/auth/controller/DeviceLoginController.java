package com.cyberacademy.domains.auth.controller;

import com.cyberacademy.common.ApiResponse;
import com.cyberacademy.domains.auth.dto.AuthResponse;
import com.cyberacademy.domains.auth.dto.SealedSecret;
import com.cyberacademy.domains.auth.model.User;
import com.cyberacademy.domains.auth.model.UserStatus;
import com.cyberacademy.domains.auth.repository.UserRepository;
import com.cyberacademy.domains.auth.service.DeviceCredentialService;
import com.cyberacademy.domains.auth.service.RateLimitService;
import com.cyberacademy.security.CurrentUserProvider;
import com.cyberacademy.security.PasswordService;
import com.cyberacademy.security.PasswordTransportService;
import com.cyberacademy.security.SessionCookies;
import com.cyberacademy.security.SessionService;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Acceso con huella desde la app (ver {@link DeviceCredentialService}).
 * Activar, listar y desactivar exigen sesión (SecurityConfig); pedir reto y entrar son públicos.
 */
@RestController
@RequestMapping("/auth/device")
public class DeviceLoginController {
    public record RegisterRequest(@NotBlank @Size(max = 100) String challenge,
                                  @NotBlank @Size(max = 400) String publicKey,
                                  @NotBlank @Size(max = 200) String signature,
                                  @Size(max = 100) String deviceName,
                                  @Size(max = 128) String currentPassword,
                                  SealedSecret sealedCurrentPassword) {}
    public record ChallengeRequest(@NotNull UUID credentialId) {}
    public record LoginRequest(@NotNull UUID credentialId,
                               @NotBlank @Size(max = 100) String challenge,
                               @NotBlank @Size(max = 200) String signature) {}

    private final DeviceCredentialService devices;
    private final CurrentUserProvider current;
    private final UserRepository users;
    private final PasswordService passwords;
    private final PasswordTransportService transport;
    private final SessionService sessions;
    private final SessionCookies cookies;
    private final RateLimitService limits;

    public DeviceLoginController(DeviceCredentialService devices, CurrentUserProvider current, UserRepository users,
                                 PasswordService passwords, PasswordTransportService transport,
                                 SessionService sessions, SessionCookies cookies, RateLimitService limits) {
        this.devices = devices; this.current = current; this.users = users; this.passwords = passwords;
        this.transport = transport; this.sessions = sessions; this.cookies = cookies; this.limits = limits;
    }

    @PostMapping("/register/challenge")
    public ApiResponse<Map<String, String>> registrationChallenge() {
        User user = current.requireCurrentUser();
        limits.check("device-register:" + user.getId());
        return ApiResponse.ok("Reto generado", Map.of("challenge", devices.registrationChallenge(user.getId())));
    }

    /** Activar exige la contraseña actual: una sesión robada no basta para registrar otro teléfono. */
    @PostMapping("/register")
    public ApiResponse<Map<String, UUID>> register(@Valid @RequestBody RegisterRequest body) {
        User user = current.requireCurrentUser();
        limits.check("device-register:" + user.getId());
        String password = transport.resolve(body.currentPassword(), body.sealedCurrentPassword());
        if (password == null || password.isEmpty() || password.length() > PasswordTransportService.MAX_PASSWORD_LENGTH
                || !passwords.verifyPassword(password, user.getPasswordHash())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "La contraseña actual no es correcta");
        }
        UUID id = devices.register(user.getId(), body.challenge(), body.publicKey(), body.signature(), body.deviceName());
        return ApiResponse.ok("Acceso con huella activado", Map.of("credentialId", id));
    }

    @GetMapping
    public ApiResponse<List<DeviceCredentialService.Device>> list() {
        return ApiResponse.ok("Dispositivos con huella", devices.list(current.requireCurrentUser().getId()));
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable UUID id) {
        if (!devices.delete(current.requireCurrentUser().getId(), id)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Dispositivo no encontrado");
        }
        return ApiResponse.ok("Acceso con huella desactivado", null);
    }

    @PostMapping("/challenge")
    public ApiResponse<Map<String, String>> loginChallenge(@Valid @RequestBody ChallengeRequest body) {
        limits.checkOrigin("device-challenge");
        return ApiResponse.ok("Reto generado", Map.of("challenge", devices.loginChallenge(body.credentialId())));
    }

    @PostMapping("/login")
    public ApiResponse<AuthResponse> login(@Valid @RequestBody LoginRequest body, HttpServletResponse response) {
        limits.check("device-login:" + body.credentialId());
        UUID userId = devices.login(body.credentialId(), body.challenge(), body.signature());
        // Mismas condiciones que el login con contraseña.
        User user = users.findById(userId).orElse(null);
        if (user == null || user.getStatus() != UserStatus.ACTIVE || !user.isEmailVerified()
                || (user.getLockedUntil() != null && user.getLockedUntil().isAfter(OffsetDateTime.now()))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "No se pudo iniciar sesión con la huella.");
        }
        cookies.write(response, sessions.create(user.getId()));
        return ApiResponse.ok("Sesión iniciada", new AuthResponse(new AuthResponse.UserSummary(
                user.getId(), user.getFirstName(), user.getLastName(), user.getEmail(), user.getRole().name())));
    }
}
