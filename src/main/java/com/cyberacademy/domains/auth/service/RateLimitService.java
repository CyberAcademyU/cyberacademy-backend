package com.cyberacademy.domains.auth.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.cyberacademy.exception.RateLimitException;
import com.cyberacademy.security.ClientIp;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** Limitador local por correo, por usuario y por IP real del cliente (ver {@link ClientIp}). */
@Service
public class RateLimitService {
    private static final int MAX_ATTEMPTS = 5;
    private static final int MAX_IP_ATTEMPTS = 50;
    private static final int MAX_CHAT_MESSAGES = 50;
    private static final long WINDOW_MS = Duration.ofMinutes(15).toMillis();

    // Cachés separadas impiden que correos arbitrarios desplacen los límites por IP.
    private final Cache<String, RateLimitRecord> emails = newCache();
    private final Cache<String, RateLimitRecord> origins = newCache();
    private final LongSupplier clock;

    public RateLimitService() {
        this(System::currentTimeMillis);
    }

    RateLimitService(LongSupplier clock) {
        this.clock = clock;
    }

    private static Cache<String, RateLimitRecord> newCache() {
        return Caffeine.newBuilder().maximumSize(100_000)
                .expireAfterAccess(Duration.ofMinutes(15)).build();
    }

    public void check(String key) {
        String operation = key.substring(0, key.indexOf(':') + 1);
        // Se cuentan también las solicitudes rechazadas por el límite de correo.
        long now = clock.getAsLong();
        long ipWait = consume(origins, operation + currentOrigin(), MAX_IP_ATTEMPTS, now);
        long emailWait = consume(emails, key, MAX_ATTEMPTS, now);
        long waitMs = Math.max(ipWait, emailWait);
        if (waitMs > 0) throw new RateLimitException((waitMs + 999) / 1000);
    }

    /** Solo límite por IP, para operaciones sin un correo que limitar antes de validarlas (p. ej. Google). */
    public void checkOrigin(String operation) {
        long wait = consume(origins, operation + ":" + currentOrigin(), MAX_IP_ATTEMPTS, clock.getAsLong());
        if (wait > 0) throw new RateLimitException((wait + 999) / 1000);
    }

    /**
     * Rocu exige sesión: el límite es por usuario y no hay tope global, para que nadie
     * pueda agotar el chat de los demás.
     */
    public void checkChat(UUID userId) {
        long wait = consume(emails, "rocu:user:" + userId, MAX_CHAT_MESSAGES, clock.getAsLong());
        if (wait > 0) throw new RateLimitException((wait + 999) / 1000);
    }

    private static String currentOrigin() {
        var attributes = RequestContextHolder.getRequestAttributes();
        return attributes instanceof ServletRequestAttributes servlet
                ? ClientIp.resolve(servlet.getRequest()) : "unknown";
    }

    private long consume(Cache<String, RateLimitRecord> cache, String key, int limit, long now) {
        AtomicLong waitMs = new AtomicLong();
        cache.asMap().compute(key, (ignored, old) -> {
            RateLimitRecord record = old == null || now - old.firstAttempt() >= WINDOW_MS
                    ? new RateLimitRecord(now, 0) : old;
            if (record.count() >= limit) {
                waitMs.set(WINDOW_MS - (now - record.firstAttempt()));
                return record;
            }
            return new RateLimitRecord(record.firstAttempt(), record.count() + 1);
        });
        return waitMs.get();
    }

    private record RateLimitRecord(long firstAttempt, int count) {}
}
