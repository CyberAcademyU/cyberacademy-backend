package com.cyberacademy.domains.auth.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Llaves EC P-256 reales, firmadas como lo hace Android Keystore (SHA256withECDSA, DER). */
class DeviceCredentialServiceTest {
    private JdbcTemplate db;
    private DeviceCredentialService devices;
    private final UUID alice = UUID.randomUUID();
    private final UUID bob = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        db = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:devices-" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", ""));
        db.execute("CREATE TABLE users(id UUID PRIMARY KEY)");
        db.execute("""
                CREATE TABLE device_credentials(id UUID PRIMARY KEY, user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                public_key TEXT NOT NULL, device_name VARCHAR(100) NOT NULL,
                created_at TIMESTAMP WITH TIME ZONE NOT NULL, last_used_at TIMESTAMP WITH TIME ZONE)""");
        db.update("INSERT INTO users(id) VALUES (?),(?)", alice, bob);
        devices = new DeviceCredentialService(db);
    }

    private static KeyPair keyPair(String curve) throws Exception {
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec(curve));
        return generator.generateKeyPair();
    }

    private static String publicKey(KeyPair pair) {
        return Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
    }

    private static String sign(KeyPair pair, String challenge) throws Exception {
        var signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(pair.getPrivate());
        signer.update(challenge.getBytes(StandardCharsets.US_ASCII));
        return Base64.getEncoder().encodeToString(signer.sign());
    }

    private UUID enroll(UUID user, KeyPair pair) throws Exception {
        String challenge = devices.registrationChallenge(user);
        return devices.register(user, challenge, publicKey(pair), sign(pair, challenge), "Pixel de prueba");
    }

    @Test void enrolledDeviceLogsInWithASignedChallenge() throws Exception {
        KeyPair phone = keyPair("secp256r1");
        UUID credential = enroll(alice, phone);
        String challenge = devices.loginChallenge(credential);
        assertEquals(alice, devices.login(credential, challenge, sign(phone, challenge)));
        assertNotNull(devices.list(alice).getFirst().lastUsedAt());
    }

    @Test void aChallengeCannotBeReplayed() throws Exception {
        KeyPair phone = keyPair("secp256r1");
        UUID credential = enroll(alice, phone);
        String challenge = devices.loginChallenge(credential);
        String signature = sign(phone, challenge);
        devices.login(credential, challenge, signature);
        assertThrows(ResponseStatusException.class, () -> devices.login(credential, challenge, signature));
    }

    @Test void aSignatureFromAnotherKeyIsRejectedAndBurnsTheChallenge() throws Exception {
        KeyPair phone = keyPair("secp256r1");
        KeyPair attacker = keyPair("secp256r1");
        UUID credential = enroll(alice, phone);
        String challenge = devices.loginChallenge(credential);
        assertThrows(ResponseStatusException.class, () -> devices.login(credential, challenge, sign(attacker, challenge)));
        // El reto ya no sirve ni siquiera con la firma buena.
        assertThrows(ResponseStatusException.class, () -> devices.login(credential, challenge, sign(phone, challenge)));
    }

    @Test void challengesAreBoundToTheirPurposeUserAndCredential() throws Exception {
        KeyPair phone = keyPair("secp256r1");
        UUID credential = enroll(alice, phone);
        // Un reto de registro de Bob no sirve para registrar en la cuenta de Alice.
        String bobChallenge = devices.registrationChallenge(bob);
        assertThrows(ResponseStatusException.class,
                () -> devices.register(alice, bobChallenge, publicKey(phone), sign(phone, bobChallenge), "x"));
        // Un reto de registro no sirve para entrar.
        String registration = devices.registrationChallenge(alice);
        assertThrows(ResponseStatusException.class, () -> devices.login(credential, registration, sign(phone, registration)));
        // Un reto pedido para otra credencial tampoco.
        String other = devices.loginChallenge(UUID.randomUUID());
        assertThrows(ResponseStatusException.class, () -> devices.login(credential, other, sign(phone, other)));
    }

    @Test void registrationRequiresProofOfThePrivateKey() throws Exception {
        KeyPair phone = keyPair("secp256r1");
        KeyPair other = keyPair("secp256r1");
        String challenge = devices.registrationChallenge(alice);
        assertThrows(ResponseStatusException.class,
                () -> devices.register(alice, challenge, publicKey(phone), sign(other, challenge), "x"));
        assertTrue(devices.list(alice).isEmpty());
    }

    @Test void onlyP256KeysAreAccepted() throws Exception {
        KeyPair p384 = keyPair("secp384r1");
        String challenge = devices.registrationChallenge(alice);
        assertThrows(ResponseStatusException.class,
                () -> devices.register(alice, challenge, publicKey(p384), sign(p384, challenge), "x"));
        assertThrows(ResponseStatusException.class, () -> DeviceCredentialService.parsePublicKey("no-es-base64!"));
    }

    @Test void limitsDevicesPerUser() throws Exception {
        for (int i = 0; i < DeviceCredentialService.MAX_DEVICES; i++) enroll(alice, keyPair("secp256r1"));
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> enroll(alice, keyPair("secp256r1")))
                .getStatusCode().value());
    }

    @Test void usersCanOnlyDeleteTheirOwnDevicesAndRevokedOnesCannotLogIn() throws Exception {
        KeyPair phone = keyPair("secp256r1");
        UUID credential = enroll(alice, phone);
        assertFalse(devices.delete(bob, credential));
        assertTrue(devices.delete(alice, credential));
        String challenge = devices.loginChallenge(credential);
        assertThrows(ResponseStatusException.class, () -> devices.login(credential, challenge, sign(phone, challenge)));
    }

    @Test void passwordResetRevokesEveryDevice() throws Exception {
        enroll(alice, keyPair("secp256r1"));
        enroll(alice, keyPair("secp256r1"));
        enroll(bob, keyPair("secp256r1"));
        devices.deleteAll(alice);
        assertTrue(devices.list(alice).isEmpty());
        assertEquals(1, devices.list(bob).size());
    }

    @Test void deviceNamesAreSanitized() throws Exception {
        KeyPair phone = keyPair("secp256r1");
        String challenge = devices.registrationChallenge(alice);
        devices.register(alice, challenge, publicKey(phone), sign(phone, challenge), "  Mi\u0007 teléfono\n");
        assertEquals("Mi teléfono", devices.list(alice).getFirst().name());
    }
}
