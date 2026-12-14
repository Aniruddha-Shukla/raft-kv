# RaftKV node image: builds the code with the Gradle wrapper, then runs it on a JRE.
# Used by docker-compose.yml (three nodes and a client). Contains no secrets.

FROM eclipse-temurin:25-jdk AS build
WORKDIR /src
# Gradle and the dependencies first, so code changes do not download them again.
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
RUN ./gradlew --no-daemon -q help
COPY src/main src/main
# installDist: the jars in build/install/raftkv/lib and a start script in .../bin.
# Tests are not run here; ./gradlew build and CI run them.
RUN ./gradlew --no-daemon -q installDist

FROM eclipse-temurin:25-jre
RUN useradd --system --uid 10001 raftkv && mkdir /data && chown raftkv /data
COPY --from=build /src/build/install/raftkv/ /app/
USER raftkv
ENV JAVA_OPTS="-Xmx256m" \
    RAFTKV_DATA=/data
EXPOSE 7000
# Starts raftkv.net.NodeMain; RAFTKV_ID and RAFTKV_CLUSTER come from docker-compose.yml.
ENTRYPOINT ["/app/bin/raftkv"]
