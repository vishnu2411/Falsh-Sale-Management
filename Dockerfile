# syntax=docker/dockerfile:1
# One file for every service. SERVICE picks the module. All services share the build stage.
FROM maven:3-eclipse-temurin-25 AS build
WORKDIR /src
COPY . .
# Tests need Docker, so they run in CI and not here.
RUN --mount=type=cache,target=/root/.m2 mvn -B -q -T1C -DskipTests package

FROM eclipse-temurin:25-jre
ARG SERVICE
RUN useradd --system --uid 10001 app
COPY --from=build /src/${SERVICE}/target/app.jar /app/app.jar
COPY --from=build /src/healthcheck.sh /app/healthcheck.sh
USER app
EXPOSE 8080
# The heap is a share of the container's memory limit, which leaves room for threads and buffers.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60 -XX:+ExitOnOutOfMemoryError"
HEALTHCHECK --interval=5s --timeout=3s --start-period=60s --retries=12 CMD ["bash", "/app/healthcheck.sh"]
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
