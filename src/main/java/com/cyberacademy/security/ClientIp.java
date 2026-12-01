package com.cyberacademy.security;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/**
 * IP real del cliente detrás de Render y su CDN (Cloudflare).
 *
 * <p>Cada proxy añade al FINAL de {@code X-Forwarded-For} la IP de quien le conectó, así que lo
 * que escribe el cliente queda siempre a la izquierda. Se recorre la cadena de derecha a izquierda
 * saltando los proxies de confianza (redes privadas y rangos publicados de Cloudflare); la primera
 * IP que no es de confianza es el cliente. Tomar la primera de la izquierda, como hace
 * {@code ForwardedHeaderFilter}, permite a cualquiera inventarse la IP y saltarse el rate limit.
 *
 * <p>Diagnóstico: con {@code LOGGING_LEVEL_COM_CYBERACADEMY_SECURITY=DEBUG} se registra la cadena
 * recibida y la IP elegida. Tiene que ser a nivel de paquete: Spring pasa las variables de entorno a
 * minúsculas y no pueden apuntar a una clase como {@code ClientIp}.
 */
public final class ClientIp {
    private static final Logger log = LoggerFactory.getLogger(ClientIp.class);
    private static final Pattern IPV4 = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");
    private static final Pattern IPV6 = Pattern.compile("^[0-9a-fA-F:.]{2,45}$");

    /** Redes privadas, CGNAT y rangos de Cloudflare (https://www.cloudflare.com/ips/). */
    private static final List<Cidr> TRUSTED_PROXIES = List.of(
            // Privadas / internas (balanceador de Render)
            "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "100.64.0.0/10", "127.0.0.0/8",
            "169.254.0.0/16", "::1/128", "fc00::/7", "fe80::/10",
            // Cloudflare IPv4
            "173.245.48.0/20", "103.21.244.0/22", "103.22.200.0/22", "103.31.4.0/22",
            "141.101.64.0/18", "108.162.192.0/18", "190.93.240.0/20", "188.114.96.0/20",
            "197.234.240.0/22", "198.41.128.0/17", "162.158.0.0/15", "104.16.0.0/13",
            "104.24.0.0/14", "172.64.0.0/13", "131.0.72.0/22",
            // Cloudflare IPv6
            "2400:cb00::/32", "2606:4700::/32", "2803:f800::/32", "2405:b500::/32",
            "2405:8100::/32", "2a06:98c0::/29", "2c0f:f248::/32"
    ).stream().map(Cidr::parse).toList();

    private ClientIp() {}

    public static String resolve(HttpServletRequest request) {
        String remote = request.getRemoteAddr();
        List<String> chain = new ArrayList<>();
        for (String header : Collections.list(request.getHeaders("X-Forwarded-For"))) {
            for (String hop : header.split(",")) {
                if (!hop.isBlank()) chain.add(hop.strip());
            }
        }
        String client = resolve(remote, chain);
        if (log.isDebugEnabled()) log.debug("remoteAddr={} X-Forwarded-For={} -> cliente={}", remote, chain, client);
        return client;
    }

    static String resolve(String remote, List<String> chain) {
        // Conexión directa desde una IP pública que no es un proxy: X-Forwarded-For no es fiable.
        if (!isTrustedProxy(remote)) return remote;
        for (int i = chain.size() - 1; i >= 0; i--) {
            String hop = chain.get(i);
            // Un valor que no es una IP no lo escribió un proxy de confianza: no se sigue más allá.
            if (parse(hop) == null) return remote;
            if (!isTrustedProxy(hop)) return hop;
        }
        // Toda la cadena es de confianza (p. ej. petición interna): se usa el origen más lejano.
        return chain.isEmpty() ? remote : chain.get(0);
    }

    static boolean isTrustedProxy(String ip) {
        InetAddress address = parse(ip);
        return address != null && TRUSTED_PROXIES.stream().anyMatch(cidr -> cidr.contains(address));
    }

    /** Solo literales IP: nunca se resuelve un nombre por DNS a partir de una cabecera. */
    private static InetAddress parse(String value) {
        if (value == null) return null;
        String ip = value.startsWith("[") && value.endsWith("]") ? value.substring(1, value.length() - 1) : value;
        if (!IPV4.matcher(ip).matches() && !(ip.contains(":") && IPV6.matcher(ip).matches())) return null;
        try {
            return InetAddress.getByName(ip);
        } catch (UnknownHostException e) {
            return null;
        }
    }

    private record Cidr(byte[] network, int prefix) {
        static Cidr parse(String cidr) {
            String[] parts = cidr.split("/");
            InetAddress address = ClientIp.parse(parts[0]);
            if (address == null) throw new IllegalArgumentException(cidr);
            return new Cidr(address.getAddress(), Integer.parseInt(parts[1]));
        }

        boolean contains(InetAddress address) {
            byte[] candidate = address.getAddress();
            if (candidate.length != network.length) return false;
            int full = prefix / 8, rest = prefix % 8;
            for (int i = 0; i < full; i++) if (candidate[i] != network[i]) return false;
            if (rest == 0) return true;
            int mask = 0xFF << (8 - rest) & 0xFF;
            return (candidate[full] & mask) == (network[full] & mask);
        }
    }
}
