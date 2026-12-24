FROM eclipse-temurin:21-jdk AS build
WORKDIR /app

COPY gradlew settings.gradle build.gradle ./
COPY gradle gradle
COPY src src
RUN chmod +x gradlew && ./gradlew installDist --no-daemon

FROM eclipse-temurin:21-jre
WORKDIR /app

COPY --from=build /app/build/install/ledger-sync /app/dist
COPY db db
COPY fixtures fixtures

ENV DYNAMO_ENDPOINT=http://dynamodb-local:8000

CMD ["bash", "-euo", "pipefail", "-c", "host=$(echo \"$DYNAMO_ENDPOINT\" | sed -E 's#^https?://([^:/]+).*#\\1#'); port=$(echo \"$DYNAMO_ENDPOINT\" | sed -nE 's#^https?://[^:/]+:([0-9]+).*#\\1#p'); port=${port:-80}; echo \"Waiting for DynamoDB at ${host}:${port}...\"; for i in $(seq 1 30); do if (echo > /dev/tcp/${host}/${port}) 2>/dev/null; then break; fi; sleep 1; done; /app/dist/bin/ledger-sync migrate && /app/dist/bin/ledger-sync ingest fixtures/corpus-a.jsonl && /app/dist/bin/ledger-sync backfill && /app/dist/bin/ledger-sync check-consistency && /app/dist/bin/ledger-sync report out --totals fixtures/corpus-a-totals.json"]
