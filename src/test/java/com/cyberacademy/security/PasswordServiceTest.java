package com.cyberacademy.security;

import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;

import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class PasswordServiceTest {
    private final PasswordService passwords = new PasswordService();

    @Test void newHashesUseTheLighterOwaspParameters() {
        String hash = passwords.hashPassword("contraseña-de-prueba");
        assertTrue(hash.contains("m=" + PasswordService.MEMORY_KIB + ",t=" + PasswordService.ITERATIONS + ",p=1"), hash);
        assertTrue(passwords.verifyPassword("contraseña-de-prueba", hash));
        assertFalse(passwords.verifyPassword("otra", hash));
    }

    @Test void hashesCreatedWithTheOldParametersStillVerify() {
        String old = new Argon2PasswordEncoder(16, 32, 1, 65536, 3).encode("antigua");
        assertTrue(passwords.verifyPassword("antigua", old));
        assertFalse(passwords.verifyPassword("otra", old));
    }

    @Test void neverRunsMoreHashesAtOnceThanTheLimit() throws Exception {
        var pool = Executors.newFixedThreadPool(8);
        AtomicInteger maxInUse = new AtomicInteger();
        var results = new ArrayList<Future<?>>();
        for (int i = 0; i < 8; i++) {
            results.add(pool.submit(() -> {
                passwords.hashPassword("x");
                return null;
            }));
            results.add(pool.submit(() -> {
                int inUse = PasswordService.MAX_CONCURRENT_HASHES - passwords.availableSlots();
                maxInUse.accumulateAndGet(inUse, Math::max);
                return null;
            }));
        }
        for (var r : results) r.get();
        pool.shutdown();
        assertTrue(maxInUse.get() <= PasswordService.MAX_CONCURRENT_HASHES);
        assertEquals(PasswordService.MAX_CONCURRENT_HASHES, passwords.availableSlots());
    }

    @Test void dummyVerificationRejectsAnyPassword() {
        assertFalse(passwords.verifyAgainstDummy("cualquiera"));
    }
}
