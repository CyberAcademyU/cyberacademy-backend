package com.cyberacademy.security;

import com.cyberacademy.domains.auth.model.User;
import com.cyberacademy.domains.auth.model.UserRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

@Service
public class AdminMfaService {
    private static final Logger log = LoggerFactory.getLogger(AdminMfaService.class);
    private static final long ENROLLMENT_MINUTES = 10;
    private static final long GRANT_HOURS = 8;

    private final JdbcTemplate db;
    private final boolean enabled;
    private final boolean enforced;
    private final SecretKeySpec key;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    @org.springframework.beans.factory.annotation.Autowired
    public AdminMfaService(JdbcTemplate db,
            @Value("${security.admin-mfa.enabled:false}") boolean enabled,
            @Value("${security.admin-mfa.enforced:false}") boolean enforced,
            @Value("${security.admin-mfa.encryption-key:}") String configuredKey) {
        this(db, enabled, enforced, configuredKey, Clock.systemUTC());
    }

    AdminMfaService(JdbcTemplate db, boolean enabled, boolean enforced, String configuredKey, Clock clock) {
        if (enforced && !enabled) throw new IllegalStateException("Admin MFA enforcement requires enrollment to be enabled");
        this.db = db;
        this.enabled = enabled;
        this.enforced = enforced;
        this.clock = clock;
        if (enabled) {
            byte[] decoded = Base64.getDecoder().decode(configuredKey.strip());
            if (decoded.length != 32) throw new IllegalStateException("Admin MFA requires a 32-byte Base64 key");
            key = new SecretKeySpec(decoded, "AES");
            Arrays.fill(decoded, (byte) 0);
        } else {
            key = null;
        }
    }

    private record Factor(byte[] secret, UUID pendingFamily, OffsetDateTime expiresAt,
                          OffsetDateTime enabledAt, long lastStep) {}
    public record State(boolean enabled, boolean enforced, boolean enrolled, boolean verified, boolean canEnroll) {}
    public record Setup(String secret, int periodSeconds, int digits) {
        @Override public String toString() { return "Setup[REDACTED]"; }
    }
    public record Enrollment(List<String> recoveryCodes) {
        @Override public String toString() { return "Enrollment[REDACTED]"; }
    }

    public boolean enforced() { return enforced; }

    public boolean verified(SessionService.Status session) {
        if (!enabled || session == null) return false;
        return Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM admin_mfa_session_grants g
              JOIN admin_mfa_factors m ON m.user_id=g.user_id
              WHERE g.family_id=? AND g.user_id=? AND g.verified_at>? AND m.enabled_at IS NOT NULL)
            """, Boolean.class, session.sessionId(), session.userId(), now().minusHours(GRANT_HOURS)));
    }

    @Transactional(readOnly = true)
    public State status(User user, SessionService.Status session) {
        requireAdminSession(user, session);
        if (!enabled) return new State(false, false, false, false, false);
        Factor f = find(user.getId(), false);
        boolean enrolled = f != null && f.enabledAt != null;
        return new State(true, enforced, enrolled, enrolled && verified(session), !enrolled && !enforced);
    }

    @Transactional
    public Setup start(User user, SessionService.Status session) {
        requireAdminSession(user, session);
        allowEnrollment();
        byte[] secret = randomBytes(20);
        try {
            int rows = db.update("""
                INSERT INTO admin_mfa_factors(user_id,secret,pending_family_id,pending_expires_at)
                VALUES (?,?,?,?) ON CONFLICT (user_id) DO UPDATE SET
                    secret=excluded.secret, pending_family_id=excluded.pending_family_id,
                    pending_expires_at=excluded.pending_expires_at
                WHERE admin_mfa_factors.enabled_at IS NULL
                """, user.getId(), encrypt(user.getId(), secret), session.sessionId(), now().plusMinutes(ENROLLMENT_MINUTES));
            if (rows != 1) throw new ResponseStatusException(HttpStatus.CONFLICT, "El segundo factor ya está configurado.");
            return new Setup(AdminTotp.base32(secret), 30, 6);
        } finally {
            Arrays.fill(secret, (byte) 0);
        }
    }

    @Transactional
    public Enrollment confirm(User user, SessionService.Status session, String submitted) {
        requireAdminSession(user, session);
        allowEnrollment();
        Factor f = find(user.getId(), true);
        var now = now();
        if (f == null || f.enabledAt != null || !session.sessionId().equals(f.pendingFamily)
                || f.expiresAt == null || !f.expiresAt.isAfter(now)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "La configuración venció o ya se completó.");
        }
        long step = counter(user.getId(), f, submitted);
        if (step < 0) throw invalid();
        db.update("""
            UPDATE admin_mfa_factors SET enabled_at=?, pending_family_id=NULL, pending_expires_at=NULL, last_step=?
            WHERE user_id=?
            """, now, step, user.getId());
        var codes = new ArrayList<String>();
        for (int i = 0; i < 8; i++) {
            String code = "r-" + HexFormat.of().formatHex(randomBytes(16));
            db.update("INSERT INTO admin_mfa_recovery_codes(user_id,code_hash) VALUES (?,?)",
                    user.getId(), SessionService.hash(code));
            codes.add(code);
        }
        grant(session);
        log.info("MFA administrativo configurado userId={}", user.getId());
        return new Enrollment(List.copyOf(codes));
    }

    @Transactional
    public void verify(User user, SessionService.Status session, String value) {
        requireAdminSession(user, session);
        if (!enabled) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Verificación no habilitada.");
        Factor f = find(user.getId(), true);
        if (f == null || f.enabledAt == null) throw invalid();
        String code = value == null ? "" : value.strip();
        if (code.matches("r-[a-fA-F0-9]{32}")) {
            if (db.update("DELETE FROM admin_mfa_recovery_codes WHERE user_id=? AND code_hash=?",
                    user.getId(), SessionService.hash(code.toLowerCase(java.util.Locale.ROOT))) != 1) throw invalid();
            log.info("Código de recuperación de MFA administrativo utilizado userId={}", user.getId());
        } else {
            long step = counter(user.getId(), f, code);
            if (step < 0) throw invalid();
            db.update("UPDATE admin_mfa_factors SET last_step=? WHERE user_id=?", step, user.getId());
        }
        grant(session);
    }

    private long counter(UUID uid, Factor f, String submitted) {
        byte[] secret = decrypt(uid, f.secret);
        try {
            return AdminTotp.acceptedCounter(secret, submitted, clock.instant().getEpochSecond(), f.lastStep);
        } finally {
            Arrays.fill(secret, (byte) 0);
        }
    }

    private void grant(SessionService.Status session) {
        db.update("""
            INSERT INTO admin_mfa_session_grants(family_id,user_id,verified_at) VALUES (?,?,?)
            ON CONFLICT (family_id) DO UPDATE SET verified_at=excluded.verified_at
            """, session.sessionId(), session.userId(), now());
    }

    private Factor find(UUID uid, boolean lock) {
        return db.query("""
            SELECT secret,pending_family_id,pending_expires_at,enabled_at,last_step FROM admin_mfa_factors WHERE user_id=?
            """ + (lock ? " FOR UPDATE" : ""), (rs, n) -> new Factor(rs.getBytes("secret"),
                rs.getObject("pending_family_id", UUID.class), rs.getObject("pending_expires_at", OffsetDateTime.class),
                rs.getObject("enabled_at", OffsetDateTime.class), rs.getLong("last_step")), uid)
                .stream().findFirst().orElse(null);
    }

    private void requireAdminSession(User user, SessionService.Status session) {
        if (user.getRole() != UserRole.ADMIN || session == null || !user.getId().equals(session.userId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Sesión administrativa requerida.");
        }
    }

    private void allowEnrollment() {
        if (!enabled || enforced) throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                "El alta del autenticador no está disponible.");
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Código inválido o vencido.");
    }

    private OffsetDateTime now() { return OffsetDateTime.now(clock); }

    private byte[] randomBytes(int size) { byte[] value = new byte[size]; random.nextBytes(value); return value; }

    private byte[] encrypt(UUID uid, byte[] plain) {
        byte[] nonce = randomBytes(12);
        byte[] body = crypt(Cipher.ENCRYPT_MODE, uid, nonce, plain);
        return ByteBuffer.allocate(nonce.length + body.length).put(nonce).put(body).array();
    }

    private byte[] decrypt(UUID uid, byte[] stored) {
        return crypt(Cipher.DECRYPT_MODE, uid, Arrays.copyOfRange(stored, 0, 12),
                Arrays.copyOfRange(stored, 12, stored.length));
    }

    private byte[] crypt(int mode, UUID uid, byte[] nonce, byte[] bytes) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, key, new GCMParameterSpec(128, nonce));
            cipher.updateAAD(("cyberacademy:admin-totp:v1:" + uid).getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(bytes);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Admin MFA key unavailable or data invalid", e);
        }
    }
}
