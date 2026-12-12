# SEC-6 (#62): pinned by digest (the multi-arch index, read with `docker buildx imagetools inspect
# eclipse-temurin:17-jre` on 2026-12-12), so a re-pushed tag can't change what ships. Dependabot
# (.github/dependabot.yml) bumps the digest; never edit it from memory. Runs as the non-root uid 10001.
FROM eclipse-temurin:17-jre@sha256:7b3f930567d8ba7b2abb76dda6a57a4ee8d626e561358e59913dd10a86284acf

WORKDIR /app

COPY server/build/install/server/ /app/

RUN groupadd --gid 10001 pynapli \
    && useradd --uid 10001 --gid pynapli --home-dir /app --shell /usr/sbin/nologin pynapli \
    && mkdir -p /app/.pynapli-local-media \
    && chown -R pynapli:pynapli /app

ENV PYNAPLI_ENV=staging

EXPOSE 8080

USER pynapli

ENTRYPOINT ["/app/bin/server"]
