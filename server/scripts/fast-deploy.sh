#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SERVER_DIR="$ROOT_DIR/server"
CONTAINER="${LEGADO_CONTAINER:-legado-server}"
PORT="${LEGADO_PORT:-28095}"

MODE="backend"
FORCE=0
for arg in "$@"; do
  case "$arg" in
    --web) MODE="web" ;;
    --all) MODE="all" ;;
    --force) FORCE=1 ;;
    -h|--help)
      echo "Usage: $0 [--web | --all] [--force]"
      echo "  (default) Incrementally build server-*.jar on host and hot-reload into $CONTAINER"
      echo "  --web     Build web/dist, pack legado-web-static.jar and hot-reload into $CONTAINER"
      echo "  --all     Hot-reload both backend jar and web static jar"
      echo "  --force   Skip dependency manifest freshness check"
      exit 0
      ;;
    *)
      echo "Unknown option: $arg" >&2
      exit 1
      ;;
  esac
done

START_TS="$(date +%s)"

if ! docker inspect "$CONTAINER" >/dev/null 2>&1; then
  echo "Container '$CONTAINER' not found. Run full compose build first:" >&2
  echo "  docker compose --env-file .env -f server/compose.server.yml up -d --build" >&2
  exit 1
fi

if [[ "$FORCE" -eq 0 && "$MODE" != "web" ]]; then
  CONTAINER_CREATED_ISO="$(docker inspect --format '{{.Created}}' "$CONTAINER")"
  CONTAINER_CREATED_EPOCH="$(date -d "$CONTAINER_CREATED_ISO" +%s 2>/dev/null || echo 0)"
  for dep_file in "$SERVER_DIR/server/build.gradle" "$SERVER_DIR/gradle/libs.versions.toml"; do
    if [[ -f "$dep_file" ]]; then
      FILE_EPOCH="$(stat -c %Y "$dep_file")"
      if [[ "$FILE_EPOCH" -gt "$CONTAINER_CREATED_EPOCH" ]]; then
        echo "Warning: $(basename "$dep_file") was modified after container '$CONTAINER' was built." >&2
        echo "If dependencies changed, rebuild the image once with:" >&2
        echo "  docker compose --env-file .env -f server/compose.server.yml up -d --build" >&2
        echo "Or re-run with --force to hot-reload the app jar anyway." >&2
        exit 2
      fi
    fi
  done
fi

if [[ "$MODE" == "backend" || "$MODE" == "all" ]]; then
  T0="$(date +%s)"
  echo "[1/3] Building server jar incrementally with host Gradle daemon..."
  (cd "$SERVER_DIR" && ./gradlew :server:jar -Plegado.skipWebBuild=true --console=plain)
  JAR_PATH="$(find "$SERVER_DIR/server/build/libs" -maxdepth 1 -name 'server-*.jar' ! -name '*-all.jar' | head -n 1)"
  if [[ -z "$JAR_PATH" || ! -f "$JAR_PATH" ]]; then
    echo "Built server jar not found in $SERVER_DIR/server/build/libs" >&2
    exit 1
  fi
  JAR_NAME="$(basename "$JAR_PATH")"
  echo "[2/3] Copying $JAR_NAME ($(du -h "$JAR_PATH" | awk '{print $1}')) into $CONTAINER:/app/lib/$JAR_NAME ($(($(date +%s) - T0))s)..."
  docker cp "$JAR_PATH" "$CONTAINER:/app/lib/$JAR_NAME"
fi

if [[ "$MODE" == "web" || "$MODE" == "all" ]]; then
  T0="$(date +%s)"
  echo "[web] Building frontend assets..."
  npm --prefix "$SERVER_DIR/web" run build
  TMP_DIR="$(mktemp -d)"
  trap 'rm -rf "$TMP_DIR"' EXIT
  mkdir -p "$TMP_DIR/static"
  cp -a "$SERVER_DIR/web/dist/." "$TMP_DIR/static/"
  jar --create --file "$TMP_DIR/legado-web-static.jar" -C "$TMP_DIR" static
  echo "[web] Copying legado-web-static.jar ($(du -h "$TMP_DIR/legado-web-static.jar" | awk '{print $1}')) into $CONTAINER ($(($(date +%s) - T0))s)..."
  docker cp "$TMP_DIR/legado-web-static.jar" "$CONTAINER:/app/lib/legado-web-static.jar"
fi

echo "[3/3] Restarting $CONTAINER..."
docker restart "$CONTAINER" >/dev/null

for _ in $(seq 1 40); do
  CODE="$(curl -sS -o /dev/null -w '%{http_code}' "http://127.0.0.1:${PORT}/" 2>/dev/null || true)"
  if [[ "$CODE" =~ ^[234][0-9][0-9]$ ]]; then
    echo "Ready: http://127.0.0.1:${PORT}/ (HTTP $CODE) in $(($(date +%s) - START_TS))s"
    exit 0
  fi
  sleep 0.5
done

echo "Container restarted, but http://127.0.0.1:${PORT}/ did not respond within 20s." >&2
docker logs --tail 25 "$CONTAINER" >&2 || true
exit 1
