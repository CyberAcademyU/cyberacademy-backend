# Fotos de perfil: Supabase Storage

Preparar primero fuera de producción. No se requieren cambios en Android, MFA,
cookies ni videos. El flujo anterior se conserva para versiones anteriores.

1. Aplicar `V18__profile_photo_storage.sql` en un entorno de prueba. La migración
   es compatible con los lectores existentes y no copia las fotos antiguas.
2. Crear en Storage, vía Dashboard/API, el bucket privado
   `cyberacademy-profile-photos` con límite de 262144 bytes y tipos
   `image/jpeg` y `image/webp`. No añadir políticas públicas ni de escritura
   directa para usuarios anónimos. Configurar el origen web autorizado si aplica.
3. Configurar solo en el backend `APP_PROFILE_PHOTO_STORAGE_URL` (origen HTTPS
   del proyecto) y `APP_PROFILE_PHOTO_STORAGE_KEY` (clave secreta de servidor
   de Supabase; nunca configurar en Angular, ni en el repositorio). Ambos
   vacíos mantienen las subidas anteriores para una base que ya tenga V18.
   No quitar la configuración una vez existan fotos almacenadas en el bucket.
4. Desplegar backend primero, frontend después. Permitir solamente el origen
   Supabase previsto en `connect-src` e `img-src` si la web usa CSP.
5. Probar con una imagen sintética: subir, sustituir, quitar y restaurar avatar;
   verificar acceso propio, administrador y clasificación según visibilidad, más
   rechazo del acceso anónimo de Storage. Confirmar también que las fotos existentes
   continúan disponibles. Medir bytes servidos por Render antes y después.

El navegador sube un JPEG cuadrado de 256 px directamente a un objeto privado
temporal. La API comprueba dueño y vencimiento, lee como máximo 128 KiB para
validación y publica un WebP reencodado. Una lectura nueva autoriza en la API y
se redirige a Storage con un enlace reutilizable por 60 segundos. La limpieza
espera tres horas desde la autorización para no borrar archivos mientras un
enlace de subida (vigente dos horas) siga pudiendo crearlos. El bucket no es
de lectura pública y el token de lectura no se guarda en la base.
