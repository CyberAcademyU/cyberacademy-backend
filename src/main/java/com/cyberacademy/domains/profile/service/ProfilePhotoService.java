package com.cyberacademy.domains.profile.service;

import com.cyberacademy.domains.auth.model.*;
import com.cyberacademy.domains.auth.repository.UserRepository;
import com.cyberacademy.domains.auth.service.RateLimitService;
import com.cyberacademy.security.CurrentUserProvider;
import com.cyberacademy.domains.profile.dto.ProfileResponse;
import dev.matrixlab.webp4j.WebPCodec;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.util.*;
import java.util.concurrent.Semaphore;

@Service
public class ProfilePhotoService {
    private final ProfilePhotoRepository photos;
    private final UserRepository users;
    private final CurrentUserProvider current;
    private final ProfileService profiles;
    private final RateLimitService limits;
    private final ProfilePhotoStorage storage;
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ProfilePhotoService.class);
    private final Semaphore capacity = new Semaphore(2);

    public ProfilePhotoService(ProfilePhotoRepository photos, UserRepository users,
            CurrentUserProvider current, ProfileService profiles, RateLimitService limits, ProfilePhotoStorage storage) {
        this.photos = photos; this.users = users; this.current = current; this.profiles = profiles; this.limits = limits; this.storage = storage;
    }

    @PostConstruct
    void verifyWebpSupport() {
        if (!WebPCodec.isAvailable())
            throw new IllegalStateException("El conversor WebP no está disponible en esta plataforma.");
    }

    @Transactional
    public ProfileResponse upload(MultipartFile file) {
        User user = current.requireCurrentUser();
        limits.check("profile-picture:" + user.getId());
        if (file.isEmpty() || file.getSize() > 2 * 1024 * 1024) throw invalid();
        if (!capacity.tryAcquire())
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Intenta subir la foto en unos segundos.");
        try {
            photos.save(user.getId(), normalize(file.getBytes()));
        } catch (IOException | IllegalArgumentException e) { throw invalid(); }
        finally { capacity.release(); }
        user.setAvatar(null);
        users.saveAndFlush(user);
        return profiles.getMyProfile();
    }

    public record UploadTicket(UUID version, java.net.URI uploadUrl) {}

    @Transactional
    public UploadTicket prepareUpload() {
        User user = current.requireCurrentUser();
        if (!storage.enabled()) throw notFound();
        limits.check("profile-picture:" + user.getId());
        UUID version = UUID.randomUUID();
        photos.issueUpload(user.getId(), version);
        return new UploadTicket(version, storage.issueUpload(version));
    }

    @Transactional
    public ProfileResponse completeUpload(UUID version) {
        User user = current.requireCurrentUser();
        if (!storage.enabled()) throw notFound();
        if (!photos.lockUpload(user.getId(), version)) {
            if (photos.storedOwner(version).filter(user.getId()::equals).isPresent()) return profiles.getMyProfile();
            throw notFound();
        }
        if (!capacity.tryAcquire())
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Intenta subir la foto en unos segundos.");
        try {
            storage.putNormalized(version, normalize(storage.readStaging(version), 256));
        } catch (IOException | IllegalArgumentException e) { throw invalid(); }
        finally { capacity.release(); }
        photos.saveStored(user.getId(), version);
        user.setAvatar(null);
        users.saveAndFlush(user);
        return profiles.getMyProfile();
    }

    @Transactional(readOnly = true)
    public java.net.URI redirect(UUID version) {
        if (!storage.enabled()) return null;
        var owner = photos.storedOwner(version);
        if (owner.isEmpty()) return null;
        authorize(current.requireCurrentUser(), owner.get());
        return storage.issueRead(version);
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 300000, initialDelay = 60000)
    public void cleanupStorage() {
        if (!storage.enabled()) return;
        for (var expired : photos.cleanupBatch()) {
            try {
                storage.delete(expired.version(), expired.removeFinal());
                photos.finishCleanup(expired);
            } catch (ResponseStatusException e) {
                log.warn("No se pudo completar la limpieza de fotos en Storage; se reintentará.");
                return;
            }
        }
    }

    @Transactional
    public ProfileResponse remove() {
        User user = current.requireCurrentUser();
        limits.check("profile-picture:" + user.getId());
        photos.delete(user.getId());
        return profiles.getMyProfile();
    }

    @Transactional
    public ProfileResponse chooseAvatar(String avatar) {
        User user = current.requireCurrentUser();
        if (user.getRole() != UserRole.STUDENT) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        if (avatar == null || !avatar.matches("op-0[1-8]")) throw invalid();
        limits.check("profile-picture:" + user.getId());
        photos.delete(user.getId());
        user.setAvatar(avatar);
        users.saveAndFlush(user);
        return profiles.getMyProfile();
    }

    @Transactional
    public byte[] read(UUID version) {
        User viewer = current.requireCurrentUser();
        var photo = photos.find(version).orElseThrow(ProfilePhotoService::notFound);
        authorize(viewer, photo.userId());
        byte[] image = photo.image();
        if (image == null) throw notFound();
        // Convertir miniaturas antiguas una sola vez, después de validar permisos.
        // Si el conversor está ocupado, servir el JPEG válido y reintentar después.
        if (!isWebp(image) && capacity.tryAcquire()) {
            try {
                byte[] converted = normalize(image);
                photos.convertLegacy(version, converted);
                return converted;
            } catch (IOException | IllegalArgumentException | ResponseStatusException e) {
                // Las fotos existentes siguen disponibles aunque falle una conversión.
                return image;
            } finally { capacity.release(); }
        }
        return image;
    }

    private void authorize(User viewer, UUID ownerId) {
        User owner = users.findById(ownerId).orElseThrow(ProfilePhotoService::notFound);
        boolean self = viewer.getId().equals(owner.getId());
        boolean admin = viewer.getRole() == UserRole.ADMIN && owner.getRole() == UserRole.STUDENT;
        boolean leaderboard = viewer.getRole() == UserRole.STUDENT && owner.getRole() == UserRole.STUDENT
                && owner.isShowInLeaderboard() && owner.getStatus() == UserStatus.ACTIVE && owner.isEmailVerified();
        if (!self && !admin && !leaderboard) throw notFound();
    }

    /** Lado corto mínimo, en píxeles, de la imagen decodificada antes de reducirla a 256 px. */
    static final int DECODE_SHORT_EDGE = 512;

    /** Bound pixels before decoding; re-encode PNG/JPEG to WebP without metadata. */
    static byte[] normalize(byte[] bytes) throws IOException {
        return normalize(bytes, 6000);
    }

    private static byte[] normalize(byte[] bytes, int maxEdge) throws IOException {
        if (bytes.length == 0 || bytes.length > 2 * 1024 * 1024) throw invalid();
        try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw invalid();
            var reader = readers.next();
            try {
                reader.setInput(input, true, true);
                String format = reader.getFormatName().toLowerCase(Locale.ROOT);
                if (!Set.of("png", "jpeg", "jpg").contains(format)) throw invalid();
                int width = reader.getWidth(0), height = reader.getHeight(0);
                if (width < 1 || height < 1 || width > maxEdge || height > maxEdge || (long) width * height > 16000000) throw invalid();
                // Decodificar submuestreado: la miniatura final es de 256 px, así que basta con que
                // el lado corto quede en ~512 px. Una foto de 16 MP ocupaba ~64 MB de heap al
                // decodificarse entera; así ocupa 1-3 MB y no empuja al contenedor fuera de 512 MB.
                int step = Math.max(1, Math.min(width, height) / DECODE_SHORT_EDGE);
                var param = reader.getDefaultReadParam();
                param.setSourceSubsampling(step, step, 0, 0);
                var source = reader.read(0, param);
                int sw = source.getWidth(), sh = source.getHeight();
                int edge = Math.min(sw, sh), x = (sw - edge) / 2, y = (sh - edge) / 2;
                var target = new BufferedImage(256, 256, BufferedImage.TYPE_INT_RGB);
                var graphics = target.createGraphics();
                try {
                    graphics.setColor(Color.WHITE);
                    graphics.fillRect(0, 0, 256, 256);
                    graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                    graphics.drawImage(source, 0, 0, 256, 256, x, y, x + edge, y + edge, null);
                } finally { graphics.dispose(); source.flush(); }
                try {
                    // Calidad visual alta; no lanzar hilos nativos adicionales por foto.
                    byte[] encoded = WebPCodec.encodeImage(target, 82.0f, false, false);
                    if (encoded.length > 262144) throw invalid();
                    return encoded;
                } finally { target.flush(); }
            } finally { reader.dispose(); }
        }
    }

    public static boolean isWebp(byte[] image) {
        return image.length >= 12 && image[0] == 'R' && image[1] == 'I'
                && image[2] == 'F' && image[3] == 'F' && image[8] == 'W'
                && image[9] == 'E' && image[10] == 'B' && image[11] == 'P';
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Usa una imagen JPG o PNG de hasta 2 MB y 16 megapíxeles.");
    }
    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Foto no disponible.");
    }
}
