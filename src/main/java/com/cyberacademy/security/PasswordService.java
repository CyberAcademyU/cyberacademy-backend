package com.cyberacademy.security;

import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

@Service
public class PasswordService {

    /**
     * Argon2id con una de las configuraciones equivalentes que recomienda OWASP:
     * 19 MiB de memoria, 2 iteraciones, 1 hilo (salt 16 bytes, hash 32 bytes).
     * La anterior (64 MiB, 3 iteraciones) ofrecía una seguridad comparable pero reservaba 64 MiB
     * por operación, y el contenedor de Render tiene 512 MB: unas pocas a la vez lo tumbaban.
     * Los hashes existentes guardan sus propios parámetros y se siguen verificando igual.
     */
    static final int MEMORY_KIB = 19456;
    static final int ITERATIONS = 2;

    /** Operaciones Argon2 simultáneas. El resto espera: una ráfaga de logins no agota la memoria. */
    static final int MAX_CONCURRENT_HASHES = 2;
    private static final long WAIT_SECONDS = 15;

    private final Argon2PasswordEncoder encoder = new Argon2PasswordEncoder(16, 32, 1, MEMORY_KIB, ITERATIONS);
    private final Semaphore slots = new Semaphore(MAX_CONCURRENT_HASHES, true);

    /**
     * Hash dummy generado al arrancar con una contraseña aleatoria que nadie conoce.
     * Se usa para verificar contraseñas de correos inexistentes: así el tiempo de
     * respuesta es el mismo que el de un usuario real y no se puede enumerar
     * cuentas midiendo latencias.
     */
    private final String dummyHash = encoder.encode(UUID.randomUUID().toString());

    public String hashPassword(String rawPassword) {
        return limited(() -> encoder.encode(rawPassword));
    }

    public boolean verifyPassword(String rawPassword, String encodedPassword) {
        return limited(() -> encoder.matches(rawPassword, encodedPassword));
    }

    /** Verifica la contraseña contra el hash dummy (constante de tiempo comparable a un usuario real). */
    public boolean verifyAgainstDummy(String rawPassword) {
        return limited(() -> encoder.matches(rawPassword, dummyHash));
    }

    private <T> T limited(Supplier<T> operation) {
        boolean acquired;
        try {
            acquired = slots.tryAcquire(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            acquired = false;
        }
        if (!acquired) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "El servidor está ocupado. Intenta de nuevo en unos segundos.");
        }
        try {
            return operation.get();
        } finally {
            slots.release();
        }
    }

    int availableSlots() {
        return slots.availablePermits();
    }
}
