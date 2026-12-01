package com.cyberacademy.domains.auth.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

/**
 * Acceso con huella: credenciales de dispositivo con llave asimétrica.
 *
 * <p>El teléfono crea un par EC P-256 en su chip de seguridad (Android Keystore) que solo firma
 * tras una verificación biométrica. Aquí se guarda únicamente la llave pública. Para entrar, el
 * servidor entrega un reto aleatorio de un solo uso y el teléfono lo firma: la contraseña nunca se
 * guarda en el dispositivo y cada credencial se puede revocar.
 */
@Service
public class DeviceCredentialService {
    static final int MAX_DEVICES = 5;
    static final Duration CHALLENGE_TTL = Duration.ofMinutes(2);
    private static final SecureRandom RANDOM = new SecureRandom();

    public record Device(UUID id, String name, OffsetDateTime createdAt, OffsetDateTime lastUsedAt) {}
    /** Reto pendiente: de registro (lleva el usuario) o de acceso (lleva la credencial). */
    private record Pending(Purpose purpose, UUID userId, UUID credentialId) {}
    private enum Purpose { REGISTER, LOGIN }

    // Una sola instancia en Render: basta con memoria. Caducan solos y se borran al usarse.
    private final Cache<String, Pending> challenges = Caffeine.newBuilder()
            .expireAfterWrite(CHALLENGE_TTL).maximumSize(10_000).build();
    private final JdbcTemplate db;

    public DeviceCredentialService(JdbcTemplate db) {
        this.db = db;
    }

    public String registrationChallenge(UUID userId) {
        return issue(new Pending(Purpose.REGISTER, userId, null));
    }

    /** Registra la llave pública tras comprobar que el dispositivo tiene la privada (firma del reto). */
    @Transactional
    public UUID register(UUID userId, String challenge, String publicKey, String signature, String deviceName) {
        Pending pending = take(challenge);
        if (pending == null || pending.purpose() != Purpose.REGISTER || !userId.equals(pending.userId())) {
            throw invalid("La solicitud caducó. Vuelve a intentarlo.");
        }
        PublicKey key = parsePublicKey(publicKey);
        if (!verify(key, challenge, signature)) throw invalid("No se pudo verificar la huella. Vuelve a intentarlo.");
        Integer count = db.queryForObject("SELECT count(*) FROM device_credentials WHERE user_id=?", Integer.class, userId);
        if (count != null && count >= MAX_DEVICES) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Ya tienes " + MAX_DEVICES + " dispositivos con huella. Desactiva alguno desde tu perfil.");
        }
        UUID id = UUID.randomUUID();
        db.update("INSERT INTO device_credentials(id,user_id,public_key,device_name,created_at) VALUES (?,?,?,?,?)",
                id, userId, publicKey.strip(), cleanName(deviceName), OffsetDateTime.now());
        return id;
    }

    /** Reto de acceso. No revela si la credencial existe: eso solo se sabe al verificar la firma. */
    public String loginChallenge(UUID credentialId) {
        return issue(new Pending(Purpose.LOGIN, null, credentialId));
    }

    /** Devuelve el usuario si la firma del reto es válida para esa credencial. */
    @Transactional
    public UUID login(UUID credentialId, String challenge, String signature) {
        Pending pending = take(challenge);
        if (pending == null || pending.purpose() != Purpose.LOGIN || !credentialId.equals(pending.credentialId())) {
            throw invalid("La solicitud caducó. Vuelve a intentarlo.");
        }
        var rows = db.query("SELECT user_id, public_key FROM device_credentials WHERE id=?",
                (rs, n) -> new Object[] {rs.getObject("user_id", UUID.class), rs.getString("public_key")}, credentialId);
        if (rows.isEmpty()) throw revoked();
        UUID userId = (UUID) rows.getFirst()[0];
        PublicKey key;
        try {
            key = parsePublicKey((String) rows.getFirst()[1]);
        } catch (ResponseStatusException e) {
            throw revoked();
        }
        if (!verify(key, challenge, signature)) throw invalid("No se pudo verificar la huella.");
        db.update("UPDATE device_credentials SET last_used_at=? WHERE id=?", OffsetDateTime.now(), credentialId);
        return userId;
    }

    public List<Device> list(UUID userId) {
        return db.query("SELECT id, device_name, created_at, last_used_at FROM device_credentials WHERE user_id=? ORDER BY created_at",
                (rs, n) -> new Device(rs.getObject("id", UUID.class), rs.getString("device_name"),
                        rs.getObject("created_at", OffsetDateTime.class), rs.getObject("last_used_at", OffsetDateTime.class)),
                userId);
    }

    /** Solo borra credenciales del propio usuario. */
    public boolean delete(UUID userId, UUID credentialId) {
        return db.update("DELETE FROM device_credentials WHERE id=? AND user_id=?", credentialId, userId) > 0;
    }

    /** Al restablecer la contraseña (posible cuenta comprometida) se revocan todas las huellas. */
    public void deleteAll(UUID userId) {
        db.update("DELETE FROM device_credentials WHERE user_id=?", userId);
    }

    private String issue(Pending pending) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        challenges.put(challenge, pending);
        return challenge;
    }

    /** Un reto solo sirve una vez, también si la verificación falla. */
    private Pending take(String challenge) {
        if (challenge == null || challenge.length() > 100) return null;
        return challenges.asMap().remove(challenge);
    }

    static PublicKey parsePublicKey(String base64) {
        try {
            byte[] der = Base64.getDecoder().decode(base64.strip());
            if (der.length > 200) throw invalid("Llave no válida.");
            PublicKey key = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(der));
            if (!(key instanceof ECPublicKey ec) || ec.getParams().getCurve().getField().getFieldSize() != 256) {
                throw invalid("Llave no válida.");
            }
            return key;
        } catch (GeneralSecurityException | IllegalArgumentException | NullPointerException e) {
            throw invalid("Llave no válida.");
        }
    }

    /** Firma ECDSA (DER) de los bytes del reto, tal como la produce Android Keystore. */
    static boolean verify(PublicKey key, String challenge, String signature) {
        try {
            byte[] sig = Base64.getDecoder().decode(signature == null ? "" : signature.strip());
            if (sig.length == 0 || sig.length > 100) return false;
            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(key);
            verifier.update(challenge.getBytes(StandardCharsets.US_ASCII));
            return verifier.verify(sig);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    private static String cleanName(String name) {
        String clean = name == null ? "" : name.replaceAll("[\\p{Cntrl}]", "").strip();
        if (clean.isEmpty()) clean = "Dispositivo Android";
        return clean.length() > 100 ? clean.substring(0, 100) : clean;
    }

    private static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, message);
    }

    private static ResponseStatusException revoked() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED,
                "La huella de este dispositivo ya no está activa. Entra con tu contraseña.");
    }
}
