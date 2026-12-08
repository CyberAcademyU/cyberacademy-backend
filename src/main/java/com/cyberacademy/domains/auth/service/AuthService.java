package com.cyberacademy.domains.auth.service;

import com.cyberacademy.common.ApiResponse;

import com.cyberacademy.domains.auth.dto.*;
import com.cyberacademy.domains.auth.model.*;
import com.cyberacademy.domains.auth.repository.EmailOtpRepository;
import com.cyberacademy.domains.auth.repository.RevokedTokenRepository;
import com.cyberacademy.domains.auth.repository.UserRepository;
import com.cyberacademy.security.JwtService;
import com.cyberacademy.security.OtpProtectionService;
import com.cyberacademy.security.PasswordService;
import com.cyberacademy.security.PasswordTransportService;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import jakarta.servlet.http.HttpServletRequest;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private static final int MAX_FAILED_LOGIN_ATTEMPTS = 5;
    private static final int LOCK_TIME_MINUTES = 15;
    private static final String INVALID_SIGNUP_CODE = "Código inválido o vencido. Solicita uno nuevo si lo necesitas.";

    private final UserRepository userRepository;
    private final EmailOtpRepository otpRepository;
    private final RevokedTokenRepository revokedTokenRepository;
    private final RateLimitService rateLimitService;
    private final PasswordService passwordService;
    private final OtpProtectionService otpProtectionService;
    private final JwtService jwtService;
    private final EmailService emailService;
    private final EmailAddressVerifier emailAddressVerifier;
    private final PasswordTransportService passwordTransport;
    private final SecureRandom secureRandom = new SecureRandom();
    private final Clock signupClock;

    @Autowired
    public AuthService(UserRepository userRepository,
                       EmailOtpRepository otpRepository,
                       RevokedTokenRepository revokedTokenRepository,
                       RateLimitService rateLimitService,
                       PasswordService passwordService,
                       OtpProtectionService otpProtectionService,
                       JwtService jwtService,
                       EmailService emailService,
                       EmailAddressVerifier emailAddressVerifier,
                       PasswordTransportService passwordTransport) {
        this(userRepository, otpRepository, revokedTokenRepository, rateLimitService, passwordService,
                otpProtectionService, jwtService, emailService, emailAddressVerifier, passwordTransport, Clock.systemUTC());
    }

    AuthService(UserRepository userRepository, EmailOtpRepository otpRepository,
                RevokedTokenRepository revokedTokenRepository, RateLimitService rateLimitService,
                PasswordService passwordService, OtpProtectionService otpProtectionService, JwtService jwtService,
                EmailService emailService, EmailAddressVerifier emailAddressVerifier,
                PasswordTransportService passwordTransport, Clock signupClock) {
        this.signupClock = signupClock;
        this.userRepository = userRepository;
        this.otpRepository = otpRepository;
        this.revokedTokenRepository = revokedTokenRepository;
        this.rateLimitService = rateLimitService;
        this.passwordService = passwordService;
        this.otpProtectionService = otpProtectionService;
        this.jwtService = jwtService;
        this.emailService = emailService;
        this.emailAddressVerifier = emailAddressVerifier;
        this.passwordTransport = passwordTransport;
    }

    public EmailAddressVerifier.Result validateSignupRequest(String operation, String address) {
        String email = normalizeSignupEmail(address);
        // Keep both IP and email limits on the request thread, before any queue or account lookup.
        rateLimitService.check(operation + ":" + email);
        return emailAddressVerifier.verify(email);
    }

    private static String normalizeSignupEmail(String address) {
        return address.strip().toLowerCase(Locale.ROOT);
    }

    @Transactional
    public void register(RegisterRequest request) {
        String email = normalizeSignupEmail(request.getEmail());
        var existing = userRepository.findLockedByEmailIgnoreCase(email);
        if (existing.isPresent()) {
            User user = existing.get();
            var now = OffsetDateTime.now(signupClock);
            if (!PendingSignup.isUnverifiedStudent(user)) return;
            if (PendingSignup.isOpen(user, now)) {
                // Never overwrite account details or invalidate a still-usable code on repeated signup.
                if (otpRepository.findTopByUserIdAndTypeOrderByCreatedAtDescIdDesc(
                        user.getId(), OtpType.EMAIL_VERIFICATION).filter(code -> !code.isUsed()
                        && code.getExpiresAt().isAfter(now)).isEmpty()) {
                    sendSignupCode(user, email);
                }
                return;
            }
            // Replace only an expired signup while holding its row lock. Flush first so the
            // email is free before JPA inserts the replacement. PostgreSQL cascades its stale OTPs.
            userRepository.delete(user);
            userRepository.flush();
        }

        // La contraseña definitiva la establece quien controla el correo al verificarlo.
        String hashedPassword = passwordService.hashPassword(UUID.randomUUID().toString());

        // 3. Crear usuario con rol STUDENT obligatorio y pendiente de verificación
        User user = new User();
        user.setFirstName(request.getFirstName().trim());
        user.setLastName(request.getLastName().trim());
        user.setEmail(email);
        user.setPasswordHash(hashedPassword);
        user.setRole(UserRole.STUDENT); // La base de datos asegura mínimo privilegio
        user.setStatus(UserStatus.PENDING_VERIFICATION);
        user.setEmailVerified(false);

        User savedUser = userRepository.save(user);

        sendSignupCode(savedUser, email);
    }

    private void sendSignupCode(User user, String email) {
        var deadline = PendingSignup.deadline(user);
        if (!deadline.isAfter(OffsetDateTime.now(signupClock))) return;
        List<EmailOtp> previous = otpRepository.findByUserIdAndTypeAndIsUsedFalse(
                user.getId(), OtpType.EMAIL_VERIFICATION);
        previous.forEach(old -> old.setUsed(true));
        if (!previous.isEmpty()) otpRepository.saveAll(previous);

        String code = String.format(Locale.ROOT, "%06d", secureRandom.nextInt(1_000_000));
        EmailOtp otp = new EmailOtp();
        otp.setUserId(user.getId());
        otp.setEmail(email);
        otp.setOtpHash(otpProtectionService.protect(user.getId(), code));
        otp.setType(OtpType.EMAIL_VERIFICATION);
        otp.setExpiresAt(deadline);
        otp.setAttempts(0);
        otp.setUsed(false);
        otpRepository.save(otp);

        // Mail errors still roll back the transaction, without changing the public response.
        emailService.sendVerificationCode(email, user.getFirstName(), code);
    }

    @Transactional
    public ApiResponse<String> verifyOtp(VerifyOtpRequest request) {
        String email = normalizeSignupEmail(request.getEmail());

        // Rate limiting por correo para evitar fuerza bruta en el código OTP
        rateLimitService.check("verify-otp:" + email);

        // Descifrar antes de consumir el OTP: un payload inválido no debe gastar el código.
        String password = passwordTransport.resolveNewPassword(request.getPassword(), request.getSealedPassword());

        // El bloqueo del usuario serializa la verificación y el reenvío, incluso
        // cuando aún no existe una fila OTP que pueda bloquearse.
        var userOptional = userRepository.findLockedByEmailIgnoreCase(email);
        if (userOptional.isEmpty()
                || !PendingSignup.isOpen(userOptional.get(), OffsetDateTime.now(signupClock))) {
            return ApiResponse.error(INVALID_SIGNUP_CODE);
        }
        var otpOptional = otpRepository.findTopByUserIdAndTypeOrderByCreatedAtDescIdDesc(
                userOptional.get().getId(), OtpType.EMAIL_VERIFICATION
        );

        if (otpOptional.isEmpty() || otpOptional.get().isUsed()) {
            return ApiResponse.error(INVALID_SIGNUP_CODE);
        }

        EmailOtp otp = otpOptional.get();

        // Validar expiración
        var now = OffsetDateTime.now(signupClock);
        if (!otp.getExpiresAt().isAfter(now) || !PendingSignup.isOpen(userOptional.get(), now)) {
            return ApiResponse.error(INVALID_SIGNUP_CODE);
        }

        // Validar intentos (comparación en tiempo constante para evitar timing attacks)
        if (!otpProtectionService.matches(userOptional.get().getId(), request.getOtpCode().trim(), otp.getOtpHash())) {
            otp.setAttempts(otp.getAttempts() + 1);
            if (otp.getAttempts() >= otp.getMaxAttempts()) {
                otp.setUsed(true); // Invalidar por exceso de intentos
                otpRepository.save(otp);
                return ApiResponse.error(INVALID_SIGNUP_CODE);
            }
            otpRepository.save(otp);
            return ApiResponse.error(INVALID_SIGNUP_CODE);
        }

        // Código correcto: marcar como usado
        otp.setUsed(true);
        otpRepository.save(otp);

        // Activar al usuario en la base de datos
        User user = userOptional.get();
        user.setPasswordHash(passwordService.hashPassword(password));
        user.setEmailVerified(true);
        user.setEmailVerifiedAt(OffsetDateTime.now());
        user.setStatus(UserStatus.ACTIVE);
        userRepository.save(user);

        return ApiResponse.ok("Correo verificado con éxito.", "ACTIVATED");
    }

    @Transactional
    public ApiResponse<String> resendOtp(ResendOtpRequest request) {
        String email = normalizeSignupEmail(request.getEmail());
        userRepository.findLockedByEmailIgnoreCase(email).filter(user -> PendingSignup.isOpen(user, OffsetDateTime.now(signupClock)))
                .ifPresent(user -> sendSignupCode(user, email));
        return ApiResponse.ok("Si la cuenta requiere verificación, se enviará un código.", null);
    }

    @Transactional
    public ApiResponse<AuthResponse> login(LoginRequest request) {
        String email = request.getEmail().trim().toLowerCase();

        // Rate limiting por correo para evitar fuerza bruta en el inicio de sesión
        rateLimitService.check("login:" + email);

        // Descifrado del sobre híbrido; si el cliente es antiguo puede venir en claro.
        String password = passwordTransport.resolve(request.getPassword(), request.getSealedPassword());
        boolean validLength = password != null && !password.isEmpty()
                && password.length() <= PasswordTransportService.MAX_PASSWORD_LENGTH;

        var userOptional = userRepository.findByEmailIgnoreCase(email);
        if (userOptional.isEmpty()) {
            // Anti-enumeración: gastar el mismo coste de Argon2 que haría un usuario
            // real, para que el tiempo de respuesta no revele si el correo existe.
            passwordService.verifyAgainstDummy(validLength ? password : "");
            return ApiResponse.error("Correo o contraseña incorrectos");
        }

        User user = userOptional.get();

        // Bloqueo temporal por intentos fallidos
        if (user.getLockedUntil() != null && user.getLockedUntil().isAfter(OffsetDateTime.now())) {
            return ApiResponse.error("Cuenta bloqueada temporalmente por intentos fallidos. Intenta más tarde.");
        }

        // Validar contraseña con Argon2id
        if (!validLength || !passwordService.verifyPassword(password, user.getPasswordHash())) {
            user.setFailedLoginAttempts(user.getFailedLoginAttempts() + 1);
            if (user.getFailedLoginAttempts() >= MAX_FAILED_LOGIN_ATTEMPTS) {
                user.setLockedUntil(OffsetDateTime.now().plusMinutes(LOCK_TIME_MINUTES));
            }
            userRepository.save(user);
            return ApiResponse.error("Correo o contraseña incorrectos");
        }

        // Validar si verificó su correo
        if (!user.isEmailVerified() || user.getStatus() == UserStatus.PENDING_VERIFICATION) {
            return ApiResponse.error("Debes verificar tu correo antes de iniciar sesión.");
        }

        if (user.getStatus() == UserStatus.SUSPENDED) {
            return ApiResponse.error("Tu cuenta está suspendida por políticas de seguridad.");
        }

        // Restablecer intentos fallidos y actualizar último login
        user.setFailedLoginAttempts(0);
        user.setLockedUntil(null);
        user.setLastLoginAt(OffsetDateTime.now());
        userRepository.save(user);

        AuthResponse.UserSummary summary = new AuthResponse.UserSummary(
                user.getId(),
                user.getFirstName(),
                user.getLastName(),
                user.getEmail(),
                user.getRole().name()
        );

        AuthResponse response = new AuthResponse(summary);
        return ApiResponse.ok("Inicio de sesión exitoso", response);
    }

    /**
     * Revoca un JWT añadiéndolo a la lista negra. El token seguirá siendo válido
     * criptográficamente hasta su expiración, pero el filtro lo rechazará.
     */
    @Transactional
    public void revokeToken(String token) {
        Claims claims;
        UUID userId;
        try {
            claims = jwtService.getClaimsFromToken(token);
            if (claims.getId() == null || claims.getId().isBlank()
                    || claims.getSubject() == null || claims.getExpiration() == null) {
                return;
            }
            userId = UUID.fromString(claims.getSubject());
        } catch (JwtException | IllegalArgumentException e) {
            // Token inválido o ya expirado: no hay nada que revocar
            return;
        }

        Date expiration = claims.getExpiration();
        OffsetDateTime expiresAt = expiration.toInstant()
                .atZone(java.time.ZoneOffset.UTC)
                .toOffsetDateTime();
        revokedTokenRepository.save(new RevokedToken(claims.getId(), userId, expiresAt));
    }
}
