FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app

COPY pom.xml ./
COPY src ./src
RUN mvn -B -ntp package -DskipTests \
 && java -Djarmode=tools -jar target/backend-0.0.1-SNAPSHOT.jar extract --destination /app/extracted

FROM eclipse-temurin:21-jre
WORKDIR /app

# Usuario sin privilegios: si la app se viera comprometida, no tendría root en el contenedor.
RUN groupadd --system app && useradd --system --gid app --no-create-home app

# Jar extraído (app + lib/): es el formato que necesita CDS.
COPY --from=build --chown=app:app /app/extracted/ ./

# CDS (Class Data Sharing): un arranque de "entrenamiento" que se detiene al terminar de crear
# el contexto guarda las clases ya procesadas en app.jsa, y los arranques reales las leen de ahí.
# En el build no hay base de datos: se apunta a una inexistente y Hibernate no consulta metadatos.
# El JWT_SECRET de aquí solo existe durante el build y no se guarda en la imagen.
# Mismo recolector (Serial) en el entrenamiento y en producción: el archivo depende de él.
# Si app.jsa no fuera válido, Java lo ignora y arranca normal (-Xshare:auto por defecto).
RUN JWT_SECRET=cds-training-only-not-a-real-secret-0123456789abcdef0123456789 \
    java -XX:+UseSerialGC -XX:ArchiveClassesAtExit=app.jsa -Dspring.context.exit=onRefresh \
         -jar backend-0.0.1-SNAPSHOT.jar \
         --spring.profiles.active=cds-training \
         --spring.datasource.url=jdbc:postgresql://127.0.0.1:1/cds \
         --spring.datasource.username=cds --spring.datasource.password=cds \
         --spring.jpa.hibernate.ddl-auto=none \
         --spring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false \
         --spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect \
 && test -s app.jsa && chmod 444 app.jsa
USER app

# Presupuesto de memoria para los 512 MB de Render Free. Medido al arrancar: la parte que no es
# heap (metaspace, símbolos, caché de código, hilos) ronda 210 MB, y con el heap en 50 % (256 MB)
# el proceso quedaba al borde del límite en cuanto el heap crecía.
#  - Heap al 40 % (~205 MB): tras arrancar, los datos vivos son ~65 MB.
#  - Caché de código 48 MB y solo compilador C1: menos memoria y arranque más rápido.
#  - Metaspace con tope de 160 MB (usa ~95 MB) y pila de hilos de 512 KB.
#  - MALLOC_ARENA_MAX=2 evita que glibc reserve una arena de memoria por hilo.
ENV MALLOC_ARENA_MAX=2
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=40 -XX:+ExitOnOutOfMemoryError -XX:+UseSerialGC -XX:SharedArchiveFile=app.jsa -Xss512k -XX:ReservedCodeCacheSize=48m -XX:TieredStopAtLevel=1 -XX:MaxMetaspaceSize=160m -XX:MaxDirectMemorySize=32m"

EXPOSE 8080
ENTRYPOINT ["java", "-jar", "backend-0.0.1-SNAPSHOT.jar"]
