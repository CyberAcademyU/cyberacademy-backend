package com.cyberacademy.domains.profile.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Component
public class ProfilePhotoStorage {
    static final int MAX_BYTES = 128 * 1024;
    private static final String BUCKET = "cyberacademy-profile-photos";
    private final URI root;
    private final RestClient client;

    public ProfilePhotoStorage(
            @Value("${app.profile-photo-storage-url:}") String origin,
            @Value("${app.profile-photo-storage-key:}") String key) {
        if (origin.isBlank() && key.isBlank()) {
            root = null;
            client = null;
            return;
        }
        if (!origin.matches("https://[a-z0-9]+\\.supabase\\.co/?") || key.isBlank())
            throw new IllegalArgumentException("Configura un origen HTTPS de Supabase y la clave de Storage.");
        root = URI.create(origin.replaceFirst("/$", "") + "/storage/v1");
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(4)).followRedirects(HttpClient.Redirect.NEVER).build());
        factory.setReadTimeout(Duration.ofSeconds(6));
        client = RestClient.builder().requestFactory(factory).defaultHeader("apikey", key).build();
    }

    boolean enabled() { return client != null; }

    URI issueUpload(UUID version) {
        var path = "/object/upload/sign/" + BUCKET + "/" + staging(version);
        return call(() -> signed(client.post().uri(uri(path)).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of()).retrieve().body(JsonNode.class), "url", path));
    }

    byte[] readStaging(UUID version) {
        return call(() -> client.get().uri(uri("/object/authenticated/" + BUCKET + "/" + staging(version)))
                .exchange((req, res) -> {
                    if (res.getStatusCode().value() == 404 || res.getStatusCode().value() == 400)
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "No se encontró la foto subida.");
                    if (!res.getStatusCode().is2xxSuccessful()) throw unavailable();
                    var body = res.getBody().readNBytes(MAX_BYTES + 1);
                    if (body.length == 0 || body.length > MAX_BYTES)
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Foto fuera del tamaño permitido.");
                    return body;
                }));
    }

    void putNormalized(UUID version, byte[] bytes) {
        call(() -> client.post().uri(uri("/object/" + BUCKET + "/" + image(version)))
                .contentType(MediaType.parseMediaType("image/webp")).header("x-upsert", "true")
                .body(bytes).retrieve().toBodilessEntity());
    }

    URI issueRead(UUID version) {
        var path = "/object/sign/" + BUCKET + "/" + image(version);
        return call(() -> signed(client.post().uri(uri(path)).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("expiresIn", 60)).retrieve().body(JsonNode.class), "signedURL", path));
    }

    void delete(UUID version, boolean includeFinal) {
        var paths = includeFinal ? List.of(staging(version), image(version)) : List.of(staging(version));
        call(() -> client.method(org.springframework.http.HttpMethod.DELETE).uri(uri("/object/" + BUCKET))
                .contentType(MediaType.APPLICATION_JSON).body(Map.of("prefixes", paths))
                .retrieve().toBodilessEntity());
    }

    private URI signed(JsonNode response, String field, String expectedPath) {
        if (response == null || !response.hasNonNull(field)) throw unavailable();
        String url = response.get(field).asText();
        if (url.startsWith(expectedPath + "?token=")) return uri(url);
        if (url.startsWith(root + expectedPath + "?token=")) return URI.create(url);
        throw unavailable();
    }

    private URI uri(String path) {
        if (!enabled()) throw unavailable();
        return URI.create(root + path);
    }

    private static String staging(UUID version) { return "staging/" + version + ".jpg"; }
    private static String image(UUID version) { return "photos/" + version + ".webp"; }
    private static <T> T call(java.util.function.Supplier<T> operation) {
        try { return operation.get(); }
        catch (RestClientException | IllegalArgumentException e) { throw unavailable(); }
    }
    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "El almacenamiento de fotos no está disponible.");
    }
}
