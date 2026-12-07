# Etapa 1: compilar con el JDK y el Maven Wrapper del repo.
FROM eclipse-temurin:21-jdk AS build
WORKDIR /workspace

# Primero lo que cambia poco, para aprovechar la caché de capas.
COPY mvnw pom.xml ./
COPY .mvn .mvn
RUN chmod +x mvnw && ./mvnw -B -q dependency:go-offline

COPY src src
# Las pruebas corren en el CI (job build), no al construir la imagen.
RUN ./mvnw -B -q -DskipTests package \
    && cp target/chasqui-*.jar app.jar

# Etapa 2: imagen final solo con el JRE y sin privilegios de root.
FROM eclipse-temurin:21-jre
RUN groupadd --system chasqui && useradd --system --gid chasqui --no-create-home chasqui
WORKDIR /app
COPY --from=build --chown=chasqui:chasqui /workspace/app.jar app.jar

USER chasqui
EXPOSE 8080
HEALTHCHECK --interval=10s --timeout=5s --start-period=60s --retries=3 \
    CMD curl -fsS http://localhost:8080/healthz || exit 1
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "app.jar"]
