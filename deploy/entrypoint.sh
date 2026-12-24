#!/bin/sh
set -eu

DB_FILE="${EVENT_STORE_CONN__DATABASE_FILE:-/data/events.sqlite}"
mkdir -p "$(dirname "$DB_FILE")"

JVM_OPTS="${JVM_OPTS:--Xms256m -Xmx1024m -XX:MaxMetaspaceSize=256m -XX:+UseG1GC -XX:+ExitOnOutOfMemoryError}"
JAVA_CMD="java ${JVM_OPTS} --add-opens=java.base/java.nio=ALL-UNNAMED --add-opens=java.base/sun.nio.ch=ALL-UNNAMED -cp /app/app.jar clojure.main -m app.web-api.core"

if [ "${BACKUP_MODE:-litestream}" = "disabled" ]; then
    echo "Starting application with off-box Litestream replication disabled (BACKUP_MODE=disabled)." >&2
    # shellcheck disable=SC2086
    exec java $JVM_OPTS \
        --add-opens=java.base/java.nio=ALL-UNNAMED \
        --add-opens=java.base/sun.nio.ch=ALL-UNNAMED \
        -cp /app/app.jar clojure.main -m app.web-api.core
fi

if [ -n "${BACKUP_S3_BUCKET:-}" ] && [ -n "${BACKUP_S3_ENDPOINT:-}" ]; then
    export BACKUP_S3_PATH="${BACKUP_S3_PATH:-grain-starter/events.sqlite}"
    export BACKUP_S3_REGION="${BACKUP_S3_REGION:-auto}"
    if [ -z "${LITESTREAM_ACCESS_KEY_ID:-}" ] || [ -z "${LITESTREAM_SECRET_ACCESS_KEY:-}" ]; then
        echo "ERROR: BACKUP_S3_BUCKET is set but LITESTREAM_ACCESS_KEY_ID / LITESTREAM_SECRET_ACCESS_KEY are missing." >&2
        exit 1
    fi

    if [ "${BACKUP_AUTO_RESTORE:-false}" = "true" ] && [ ! -f "$DB_FILE" ]; then
        echo "No local database at ${DB_FILE}; attempting Litestream restore from off-box replica..." >&2
        litestream restore -if-db-not-exists -if-replica-exists -config /app/litestream.yml "$DB_FILE"
    fi

    exec litestream replicate -config /app/litestream.yml -exec "$JAVA_CMD"
fi

if [ "${ENV:-dev}" = "production" ]; then
    echo "ERROR: Production requires off-box backup settings (BACKUP_S3_BUCKET, BACKUP_S3_ENDPOINT, LITESTREAM_ACCESS_KEY_ID, LITESTREAM_SECRET_ACCESS_KEY) or explicit BACKUP_MODE=disabled." >&2
    exit 1
fi

echo "Starting application without Litestream (non-production environment)." >&2
# shellcheck disable=SC2086
exec java $JVM_OPTS \
    --add-opens=java.base/java.nio=ALL-UNNAMED \
    --add-opens=java.base/sun.nio.ch=ALL-UNNAMED \
    -cp /app/app.jar clojure.main -m app.web-api.core
