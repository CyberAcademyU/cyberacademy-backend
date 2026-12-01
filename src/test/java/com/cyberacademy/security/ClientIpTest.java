package com.cyberacademy.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ClientIpTest {
    private static final String RENDER_LB = "10.214.3.7";
    private static final String CLOUDFLARE = "172.70.42.10";
    private static final String CLIENT = "190.140.20.33";

    @Test void ignoresAddressesTheClientInjectsOnTheLeft() {
        assertEquals(CLIENT, ClientIp.resolve(RENDER_LB, List.of("1.2.3.4", "5.6.7.8", CLIENT)));
    }

    @Test void skipsCloudflareHopsAppendedAfterTheClient() {
        assertEquals(CLIENT, ClientIp.resolve(RENDER_LB, List.of("1.2.3.4", CLIENT, CLOUDFLARE)));
        assertEquals("2800:200:e840::1", ClientIp.resolve(RENDER_LB, List.of("2800:200:e840::1", "2606:4700:10::ac43:1")));
    }

    @Test void directPublicConnectionIgnoresForwardedHeader() {
        assertEquals(CLIENT, ClientIp.resolve(CLIENT, List.of("1.2.3.4")));
    }

    @Test void withoutHeaderUsesTheConnectionAddress() {
        assertEquals("127.0.0.1", ClientIp.resolve("127.0.0.1", List.of()));
    }

    @Test void stopsAtValuesThatAreNotIpLiterals() {
        // Nunca se resuelve un nombre por DNS ni se sigue más allá de un valor no fiable.
        assertEquals(RENDER_LB, ClientIp.resolve(RENDER_LB, List.of(CLIENT, "evil.example")));
    }

    @Test void readsEveryForwardedHeaderFromTheRequest() {
        var request = new MockHttpServletRequest();
        request.setRemoteAddr(RENDER_LB);
        request.addHeader("X-Forwarded-For", "9.9.9.9, " + CLIENT);
        request.addHeader("X-Forwarded-For", CLOUDFLARE);
        assertEquals(CLIENT, ClientIp.resolve(request));
    }

    @Test void classifiesTrustedProxies() {
        assertTrue(ClientIp.isTrustedProxy(RENDER_LB));
        assertTrue(ClientIp.isTrustedProxy(CLOUDFLARE));
        assertTrue(ClientIp.isTrustedProxy("100.64.1.1"));
        assertFalse(ClientIp.isTrustedProxy(CLIENT));
        assertFalse(ClientIp.isTrustedProxy("172.32.0.1"));
        assertFalse(ClientIp.isTrustedProxy("not-an-ip"));
    }
}
