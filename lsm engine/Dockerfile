FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
COPY src ./src
RUN mvn -q -DskipTests package

FROM eclipse-temurin:21-jre-jammy
WORKDIR /app
COPY --from=build /src/target/lsm-engine.jar /app/lsm-engine.jar
RUN mkdir -p /data && useradd --system --uid 10001 --home-dir /app lsm && chown -R lsm:lsm /app /data
USER 10001
ENV LSM_PORT=8080 LSM_DATA_DIR=/data LSM_BIND_ADDRESS=0.0.0.0
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-XX:+ExitOnOutOfMemoryError", "-jar", "/app/lsm-engine.jar"]
