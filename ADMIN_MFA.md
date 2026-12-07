# Segundo factor para administradores

La versión propuesta no activa nada por defecto. No requiere cambios de la app estudiantil.
La aplicación Android tiene una rama de revisión separada basada en `feat/app-android`.
Los clientes anteriores no deben usarse para administración cuando la exigencia esté activa:
el backend les negará el acceso hasta que utilicen un cliente que soporte el paso adicional.

## Ensayo en un entorno de pruebas

1. Aplica V17 solo a una base de pruebas de Supabase/PostgreSQL. El proyecto no ejecuta Flyway de forma automática.
2. Mantén los secretos fuera de Git. Genera una nueva clave aleatoria de 32 bytes codificada en Base64 y guárdala
   como secreto del backend (`ADMIN_MFA_ENCRYPTION_KEY`). Conserva una copia segura; no la sustituyas por otra sin
   un mecanismo de migración de los factores.
3. Despliega primero el backend de prueba y luego los clientes de prueba. Habilita el **alta**, no la exigencia:
   `ADMIN_MFA_ENABLED=true`, `ADMIN_MFA_ENFORCED=false`. Verifica primero que el estudiante y la app Android
   siguen entrando normalmente.
4. Con un administrador de pruebas, abre **Segundo factor** en el panel. Confirma la contraseña local, agrega
   la clave a un autenticador en modo basado en tiempo (seis dígitos, 30 segundos) y confirma el código.
   Guarda los códigos de recuperación fuera del navegador. Un administrador que solo use Google debe contar
   con una contraseña local comprobada antes del alta.
5. Verifica con todas las cuentas administrativas que corresponda, y con un APK construido desde la rama móvil
   de revisión si alguna cuenta administrativa usa Android. No habilites la exigencia en producción como parte de esta prueba.
6. En staging, activa `ADMIN_MFA_ENFORCED=true` y comprueba contraseña, Google y, si aplica, huella/Android;
   todos pasan por la misma barrera del backend. Verifica que la API bloquee el acceso antes del código, que una
   sesión nueva no herede una verificación, y que un código de recuperación no se pueda reutilizar.

## Detalles y recuperación

Las cuentas de estudiante no consultan las tablas administrativas. Las semillas se cifran con AES-GCM.
El backend limita intentos por cuenta e IP, impide reutilizar un paso TOTP y consume cada código de recuperación
una sola vez. La verificación se vincula a la familia de sesión actual y vence como máximo a las ocho horas,
sujeta también a las reglas previas de sesión. Los códigos se muestran una vez y no se registran en logs.
No hay un botón público para reemplazar el autenticador ni un atajo para volver a inscribirse tras activar la exigencia.

Para recuperar una cuenta que perdió todos sus factores, requiere verificación de identidad y un procedimiento
de intervención administrado. Si el cambio deja fuera al equipo durante un ensayo, desactiva **solo**
`ADMIN_MFA_ENFORCED` para recuperar el acceso anterior; no borres la migración ni cambies la clave.

La MFA con TOTP no es resistente al phishing. Para despliegues de mayor riesgo, considerar passkeys/llaves.
Referencia del algoritmo: https://www.rfc-editor.org/rfc/rfc6238
