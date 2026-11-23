FROM maven:3.9.12-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
COPY src ./src
RUN --mount=type=cache,target=/root/.m2/repository mvn -B -ntp -Dmaven.test.skip=true package

FROM eclipse-temurin:21-jre-jammy
RUN apt-get -o Acquire::Retries=3 update \
    && apt-get install -y --no-install-recommends ca-certificates curl python3 python3-venv util-linux \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 antibot \
    && useradd --uid 10001 --gid 10001 --no-create-home antibot \
    && install -d -m 0700 -o 10001 -g 10001 /var/lib/antibot/mtproto \
    && python3 -m venv /opt/mtproto
WORKDIR /app
COPY mtproto/requirements.txt ./mtproto/requirements.txt
RUN /opt/mtproto/bin/pip install --no-cache-dir --requirement ./mtproto/requirements.txt
COPY mtproto/participants.py ./mtproto/participants.py
COPY --from=build /build/target/telegram-antibot.jar ./app.jar
ENV MTPROTO_PYTHON=/opt/mtproto/bin/python \
    MTPROTO_SESSION_DIR=/var/lib/antibot/mtproto
USER 10001:10001
HEALTHCHECK --start-period=40s --interval=20s --timeout=5s --retries=3 \
    CMD curl --fail --silent --max-time 3 http://127.0.0.1:8080/actuator/health || exit 1
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
