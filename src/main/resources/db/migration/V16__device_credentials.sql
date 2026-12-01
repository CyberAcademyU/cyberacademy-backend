-- Acceso con huella en la app: cada dispositivo guarda una llave privada en su chip de seguridad
-- (Android Keystore, protegida por biometría) y aquí solo se registra la llave pública.
-- Flyway está desactivado: aplicar a mano en Supabase antes de desplegar el backend.
CREATE TABLE device_credentials (
    id           UUID PRIMARY KEY,
    user_id      UUID         NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    public_key   TEXT         NOT NULL,            -- X.509 SubjectPublicKeyInfo en Base64 (EC P-256)
    device_name  VARCHAR(100) NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    last_used_at TIMESTAMPTZ
);

CREATE INDEX idx_device_credentials_user ON device_credentials(user_id);

-- Igual que el resto de tablas: sin acceso por la API REST de Supabase.
ALTER TABLE device_credentials ENABLE ROW LEVEL SECURITY;
