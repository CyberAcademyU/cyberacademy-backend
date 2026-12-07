package com.cyberacademy.security;

import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.springframework.jdbc.core.JdbcTemplate;

class AdminTotpTest {
    private final byte[] key = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);

    @Test void matchesRfc6238Sha1VectorAndBase32() {
        assertEquals("94287082", AdminTotp.code(key, 59 / 30, 8));
        assertEquals("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", AdminTotp.base32(key));
    }

    @Test void ignoresReplaysAndCodesOutsideTimeWindow() {
        String code = AdminTotp.code(key, 100L, 6);
        assertEquals(100, AdminTotp.acceptedCounter(key, code, 3000, 99));
        assertEquals(100, AdminTotp.acceptedCounter(key, code, 3030, 99));
        assertEquals(-1, AdminTotp.acceptedCounter(key, code, 3060, 99));
        assertEquals(-1, AdminTotp.acceptedCounter(key, code, 3000, 100));
        assertEquals(-1, AdminTotp.acceptedCounter(key, "not-otp", 3000, 99));
    }

    @Test void flagsDefaultDisabledAndEnforcementMisconfigurationFailsClosed() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        assertFalse(new AdminMfaService(jdbc, false, false, "").enforced());
        assertThrows(IllegalStateException.class, () -> new AdminMfaService(jdbc, false, true, ""));
        assertThrows(IllegalStateException.class, () -> new AdminMfaService(jdbc, true, true, ""));
        assertTrue(new AdminMfaService(jdbc, true, true, Base64.getEncoder().encodeToString(new byte[32])).enforced());
        verifyNoInteractions(jdbc);
    }
}
