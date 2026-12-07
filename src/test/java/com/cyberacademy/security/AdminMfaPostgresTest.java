package com.cyberacademy.security;

import com.cyberacademy.domains.auth.model.User;
import com.cyberacademy.domains.auth.model.UserRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "CYBERACADEMY_MFA_TEST_JDBC",
        matches = "jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/mfa_test")
class AdminMfaPostgresTest {
    @Test
    void enrollmentChallengeAndRecoveryWorkAgainstAnIsolatedPostgres() {
        String url = System.getenv("CYBERACADEMY_MFA_TEST_JDBC");
        String schema = "admin_mfa_" + UUID.randomUUID().toString().replace("-", "");
        var root = new JdbcTemplate(new DriverManagerDataSource(url, "mfa_tester", ""));
        root.execute("CREATE SCHEMA " + schema);
        try {
            var source = new DriverManagerDataSource(url + "?currentSchema=" + schema, "mfa_tester", "");
            var db = new JdbcTemplate(source);
            db.execute("CREATE TABLE users(id UUID PRIMARY KEY)");
            db.execute("CREATE TABLE auth_session_families(id UUID PRIMARY KEY)");
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V17__admin_mfa.sql")).execute(source);

            var admin = new User(); admin.setId(UUID.randomUUID()); admin.setRole(UserRole.ADMIN);
            db.update("INSERT INTO users(id) VALUES (?)", admin.getId());
            var first = family(db, admin);
            var second = family(db, admin);
            var third = family(db, admin);
            byte[] key = new byte[32]; new SecureRandom().nextBytes(key);
            String encodedKey = Base64.getEncoder().encodeToString(key);
            Instant time = Instant.parse("2026-06-01T00:00:00Z");
            var prep = new AdminMfaService(db, true, false, encodedKey, Clock.fixed(time, ZoneOffset.UTC));
            var tx = new TransactionTemplate(new DataSourceTransactionManager(source));

            assertTrue(prep.status(admin, first).canEnroll());
            var setup = tx.execute(t -> prep.start(admin, first));
            byte[] secret = decode(setup.secret());
            String initial = AdminTotp.code(secret, time.getEpochSecond()/30, 6);
            assertThrows(ResponseStatusException.class, () -> tx.execute(t -> prep.confirm(admin, second, initial)));
            var codes = tx.execute(t -> prep.confirm(admin, first, initial)).recoveryCodes();
            assertEquals(8, codes.stream().distinct().count());
            assertTrue(prep.verified(first));
            assertFalse(prep.verified(second));
            assertFalse(prep.status(admin, first).canEnroll());
            assertThrows(ResponseStatusException.class, () -> tx.execute(t -> prep.start(admin, first)));

            var active = new AdminMfaService(db, true, true, encodedKey,
                    Clock.fixed(time.plusSeconds(30), ZoneOffset.UTC));
            assertThrows(ResponseStatusException.class, () -> tx.executeWithoutResult(t -> active.verify(admin, second, initial)));
            String next = AdminTotp.code(secret, time.getEpochSecond()/30 + 1, 6);
            tx.executeWithoutResult(t -> active.verify(admin, second, next));
            assertTrue(active.verified(second));
            assertThrows(ResponseStatusException.class, () -> tx.executeWithoutResult(t -> active.verify(admin, third, next)));

            tx.executeWithoutResult(t -> active.verify(admin, third, codes.getFirst()));
            assertTrue(active.verified(third));
            assertThrows(ResponseStatusException.class, () -> tx.executeWithoutResult(t -> active.verify(admin, third, codes.getFirst())));
            assertEquals(7, db.queryForObject("SELECT COUNT(*) FROM admin_mfa_recovery_codes", Integer.class));
        } finally {
            root.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private static SessionService.Status family(JdbcTemplate db, User user) {
        UUID id = UUID.randomUUID();
        db.update("INSERT INTO auth_session_families(id) VALUES (?)", id);
        return new SessionService.Status(id, user.getId(), 5000);
    }

    private static byte[] decode(String text) {
        byte[] result = new byte[text.length() * 5 / 8];
        int buffer = 0, bits = 0, out = 0;
        for (char c : text.toCharArray()) {
            buffer = (buffer << 5) | "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".indexOf(c);
            bits += 5;
            if (bits >= 8) result[out++] = (byte) (buffer >> (bits -= 8));
        }
        return result;
    }
}
