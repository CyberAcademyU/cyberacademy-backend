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

# Heap = 50 % de la memoria del contenedor (256 MB de 512 MB en Render Free). El resto lo usan
# metaspace, hilos y caché de código: con 75 % Render mataba el contenedor por memoria.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=50 -XX:+ExitOnOutOfMemoryError -XX:+UseSerialGC -XX:SharedArchiveFile=app.jsa"

EXPOSE 8080
ENTRYPOINT ["java", "-jar", "backend-0.0.1-SNAPSHOT.jar"]
