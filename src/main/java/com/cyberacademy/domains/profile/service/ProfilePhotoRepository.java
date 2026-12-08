package com.cyberacademy.domains.profile.service;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import java.util.*;

@Repository
public class ProfilePhotoRepository {
    public record Identity(String avatar, String photoUrl) {}
    public record Photo(UUID userId, byte[] image) {}
    private final NamedParameterJdbcTemplate jdbc;

    public ProfilePhotoRepository(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Map<UUID, Identity> identities(Collection<UUID> ids) {
        if (ids.isEmpty()) return Map.of();
        var result = new HashMap<UUID, Identity>();
        jdbc.query("""
            SELECT u.id, u.avatar, p.version FROM users u
            LEFT JOIN profile_photos p ON p.user_id = u.id WHERE u.id IN (:ids)
            """, Map.of("ids", ids), rs -> {
            UUID version = rs.getObject("version", UUID.class);
            result.put(rs.getObject("id", UUID.class), new Identity(rs.getString("avatar"),
                    version == null ? null : "/profile/photos/" + version));
        });
        return result;
    }

    public String url(UUID userId) {
        var identity = identities(List.of(userId)).get(userId);
        return identity == null ? null : identity.photoUrl();
    }

    public Optional<Photo> find(UUID version) {
        return jdbc.query("SELECT user_id, image FROM profile_photos WHERE version = :version",
                Map.of("version", version), (rs, n) ->
                        new Photo(rs.getObject("user_id", UUID.class), rs.getBytes("image"))).stream().findFirst();
    }

    public void save(UUID userId, byte[] image) {
        jdbc.update("""
            INSERT INTO profile_photos(user_id, version, image) VALUES (:id, :version, :image)
            ON CONFLICT (user_id) DO UPDATE SET version = EXCLUDED.version, image = EXCLUDED.image, in_storage = false
            """, Map.of("id", userId, "version", UUID.randomUUID(), "image", image));
    }

    public void delete(UUID userId) {
        jdbc.update("DELETE FROM profile_photos WHERE user_id = :id", Map.of("id", userId));
    }

    public Optional<UUID> storedOwner(UUID version) {
        return jdbc.query("SELECT user_id FROM profile_photos WHERE version = :version AND in_storage",
                Map.of("version", version), (rs, n) -> rs.getObject("user_id", UUID.class)).stream().findFirst();
    }

    public void issueUpload(UUID userId, UUID version) {
        var params = Map.of("owner", userId, "version", version);
        jdbc.queryForObject("SELECT id FROM users WHERE id = :owner FOR UPDATE", params, UUID.class);
        Long count = jdbc.queryForObject("""
            SELECT count(*) FROM profile_photo_uploads
            WHERE user_id = :owner AND started_at > now() - interval '2 hours'
            """, params, Long.class);
        if (count != null && count >= 6)
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.TOO_MANY_REQUESTS, "Intenta cambiar la foto más tarde.");
        jdbc.update("INSERT INTO profile_photo_uploads (version, user_id) VALUES (:version, :owner)", params);
    }

    public boolean lockUpload(UUID owner, UUID version) {
        return !jdbc.query("""
            SELECT t.version FROM profile_photo_uploads t
            WHERE t.version = :version AND t.user_id = :owner
              AND NOT t.completed AND t.started_at > now() - interval '10 minutes'
            FOR UPDATE
            """, Map.of("owner", owner, "version", version), (rs, n) -> rs.getObject(1, UUID.class)).isEmpty();
    }

    public void saveStored(UUID owner, UUID version) {
        jdbc.update("UPDATE profile_photo_uploads SET completed = true WHERE version = :version", Map.of("version", version));
        jdbc.update("""
            INSERT INTO profile_photos(user_id, version, image, in_storage) VALUES (:owner, :version, NULL, true)
            ON CONFLICT (user_id) DO UPDATE SET version = EXCLUDED.version, image = NULL, in_storage = true
            """, Map.of("owner", owner, "version", version));
    }

    public record Cleanup(UUID version, boolean removeFinal) {}
    public List<Cleanup> cleanupBatch() {
        return jdbc.query("""
            SELECT t.version, p.version IS NULL AS remove_final
            FROM profile_photo_uploads t LEFT JOIN profile_photos p ON p.version = t.version
            WHERE t.started_at < now() - interval '3 hours' AND (NOT t.staging_deleted OR p.version IS NULL)
            ORDER BY t.started_at LIMIT 10
            """, Map.of(), (rs, n) -> new Cleanup(rs.getObject("version", UUID.class), rs.getBoolean("remove_final")));
    }

    public void finishCleanup(Cleanup object) {
        jdbc.update(object.removeFinal() ? "DELETE FROM profile_photo_uploads WHERE version = :version"
                : "UPDATE profile_photo_uploads SET staging_deleted = true WHERE version = :version",
                Map.of("version", object.version()));
    }

    public void convertLegacy(UUID version, byte[] image) {
        // No reinsertar una foto borrada/reemplazada mientras se estaba convirtiendo.
        // No reescribir una miniatura que otra petición ya convirtió.
        jdbc.update("""
            UPDATE profile_photos SET image = :image
            WHERE version = :version AND substring(image FROM 1 FOR 2) = decode('ffd8', 'hex')
            """, Map.of("version", version, "image", image));
    }
}
