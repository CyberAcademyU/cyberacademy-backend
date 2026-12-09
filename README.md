# CyberAcademy · Backend

API REST de una plataforma web para aprender ciberseguridad con módulos, ejercicios y seguimiento del progreso. Este repositorio contiene el servidor; la interfaz está en el [repositorio frontend](https://github.com/CyberAcademyU/cyberacademy-frontend).

**[Abrir CyberAcademy](https://migueltalavera.site/) · [Ver el código que corresponde a la web](https://github.com/CyberAcademyU/cyberacademy-backend/tree/develop) · [Consultar el estado público de la API](https://backend.migueltalavera.site/api/v1/actuator/health)**

> Este README está en `master`, la rama predeterminada de GitHub. El recorrido, las rutas y el entorno local descritos abajo corresponden a `develop`, la rama que usa la web publicada. Para revisar o reproducir esa implementación, selecciona `develop` en ambos repositorios.

## Recorrido para la revisión docente

1. **Sin cuenta:** abre la web y revisa el catálogo público. Puedes consultar el listado de módulos sin crear una cuenta.
2. **Como estudiante:** en una demostración coordinada, usa una cuenta de prueba. En el registro por correo, introduce primero nombre, apellido y correo. En el paso de verificación, escribe el código recibido y elige la contraseña. El alta pendiente vence a los 15 minutos desde el inicio; reenviar el código no extiende ese plazo. El acceso con Google es una alternativa desde la pantalla de inicio de sesión.
3. **En un módulo:** sigue las tres lecturas en orden, responde sus preguntas de comprensión y completa la práctica final. La práctica tiene un solo intento y determina la nota; la web muestra el avance independientemente de la nota.
4. **Dentro de tu cuenta:** revisa el progreso y el perfil. La bandeja muestra avisos internos del equipo, y Rocu, el asistente virtual, aparece dentro de la aplicación tras completar el acceso.
5. **Vista de gestión:** el equipo puede mostrar cómo un administrador prepara módulos y preguntas, revisa el avance y envía avisos. El acceso administrativo exige un segundo factor, incluso al iniciar sesión con Google. Para esta parte usa una demostración guiada o un entorno de prueba con datos ficticios, no una cuenta administrativa de producción compartida.

## Cómo se divide el backend

La interfaz Angular consume la API Spring Boot. Los controladores reciben las peticiones, los servicios aplican las reglas y los repositorios Spring Data JPA guardan los datos en PostgreSQL (Supabase). La API se publica en Render.

| Área | Responsabilidad |
| --- | --- |
| [`auth`](https://github.com/CyberAcademyU/cyberacademy-backend/tree/develop/src/main/java/com/cyberacademy/domains/auth) y [`security`](https://github.com/CyberAcademyU/cyberacademy-backend/tree/develop/src/main/java/com/cyberacademy/security) | Registro, verificación, recuperación, acceso con Google, sesiones con cookies `HttpOnly`, permisos por rol y MFA administrativo. |
| [`module`](https://github.com/CyberAcademyU/cyberacademy-backend/tree/develop/src/main/java/com/cyberacademy/domains/module) y [`gamification`](https://github.com/CyberAcademyU/cyberacademy-backend/tree/develop/src/main/java/com/cyberacademy/domains/gamification) | Catálogo, contenido, evaluación, progreso y clasificación. La API comprueba el orden y corrige los ejercicios. |
| [`admin`](https://github.com/CyberAcademyU/cyberacademy-backend/tree/develop/src/main/java/com/cyberacademy/domains/admin) y [`messaging`](https://github.com/CyberAcademyU/cyberacademy-backend/tree/develop/src/main/java/com/cyberacademy/domains/messaging) | Resúmenes del panel y avisos para estudiantes. Los avisos aparecen en la web; no sustituyen al correo ni a las notificaciones móviles. |
| [`profile`](https://github.com/CyberAcademyU/cyberacademy-backend/tree/develop/src/main/java/com/cyberacademy/domains/profile) | Datos del perfil y foto. Los archivos de perfil usan almacenamiento privado de Supabase cuando está configurado. |
| [`rocu`](https://github.com/CyberAcademyU/cyberacademy-backend/tree/develop/src/main/java/com/cyberacademy/domains/rocu) | Asistente de ayuda, integrado con Gemini. Usa preguntas ficticias al probarlo; no introduzcas datos personales, contraseñas ni códigos. |
| [`db/migration`](https://github.com/CyberAcademyU/cyberacademy-backend/tree/develop/src/main/resources/db/migration) | Cambios del esquema SQL versionados. |

Rutas de referencia bajo `/api/v1`:

| Ruta | Uso |
| --- | --- |
| `GET /actuator/health` | Consulta pública del estado de la aplicación. No sustituye una prueba de los flujos con sesión. |
| `GET /public/modules` | Catálogo público. |
| `GET /auth/me` | Datos de la sesión actual. |
| `GET /modules/{moduleId}/progress` | Avance del usuario autenticado en un módulo. |
| `GET /messages` | Bandeja del estudiante autenticado. |
| `GET /admin/overview` | Resumen para administradores; requiere cumplir los controles de acceso. |

## Ejecutar y verificar en un entorno local

Requisitos: **JDK 21**, **Maven 3.9+** y un proyecto PostgreSQL/Supabase exclusivo para pruebas. La rama `develop` declara **Spring Boot 4.1.3** en [`pom.xml`](https://github.com/CyberAcademyU/cyberacademy-backend/blob/develop/pom.xml).

```bash
git clone --branch develop https://github.com/CyberAcademyU/cyberacademy-backend.git
cd cyberacademy-backend
mvn -B -ntp test
```

Para probar la API con la web local:

1. Prepara el esquema de la base de pruebas con los SQL de [`db/migration`](https://github.com/CyberAcademyU/cyberacademy-backend/tree/develop/src/main/resources/db/migration), en orden numérico y solo según el estado de esa base. La configuración normal no ejecuta Flyway automáticamente: Hibernate **valida** el esquema al arrancar.
2. Configura en tu terminal `SUPABASE_DB_URL`, `SUPABASE_DB_USERNAME`, `SUPABASE_DB_PASSWORD` y `JWT_SECRET` con valores **del entorno de pruebas**. Para Angular en su puerto local habitual, usa `CORS_ALLOWED_ORIGINS=http://localhost:4200` y configura el frontend local para apuntar a esta API. Solo si trabajas con HTTP en localhost, usa `SESSION_COOKIE_SECURE=false`. Conserva las cookies seguras en cualquier entorno HTTPS.
3. Arranca y comprueba la API:

   ```bash
   mvn spring-boot:run
   # En otra terminal:
   curl --fail http://localhost:8080/api/v1/actuator/health
   curl --fail http://localhost:8080/api/v1/public/modules
   ```

4. Para probar envío real de códigos, acceso con Google, fotos o integración con Gemini, configura servicios y credenciales **de prueba** para cada función. Consulta [`application.yml`](https://github.com/CyberAcademyU/cyberacademy-backend/blob/develop/src/main/resources/application.yml) y el código de la integración. No incluyas claves, cookies, códigos de verificación ni datos de estudiantes en Git, capturas o demos.

**Integración continua:** [Backend CI](https://github.com/CyberAcademyU/cyberacademy-backend/blob/develop/.github/workflows/backend.yml) ejecuta `mvn -B -ntp verify` con Java 21 y un PostgreSQL efímero. Para reproducir las pruebas de integración que dependen de PostgreSQL, prepara una base desechable y configura `MESSAGING_TEST_DATABASE_URL` siguiendo ese flujo. Nunca apuntes las pruebas a producción.

## Referencias del proyecto

- [Frontend: guía de la interfaz y arranque local](https://github.com/CyberAcademyU/cyberacademy-frontend)
- [Notas técnicas sobre sesiones](https://github.com/CyberAcademyU/cyberacademy-backend/blob/develop/SEGURIDAD.md) y [mensajería](https://github.com/CyberAcademyU/cyberacademy-backend/blob/develop/MESSAGES.md). Las instrucciones históricas de despliegue no forman parte de la demostración.
