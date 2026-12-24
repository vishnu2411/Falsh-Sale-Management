#!/usr/bin/env bash
# Rebuilds the catalog's product list from Kafka. The list stays available, but can show older stock for a moment.
set -euo pipefail
cd "$(dirname "$0")/.."

# The Java image has no curl, so send the request over a plain socket.
docker compose exec -T catalog bash -c '
  exec 3<>/dev/tcp/127.0.0.1/8080
  printf "POST /actuator/rebuild HTTP/1.0\r\nHost: localhost\r\nContent-Length: 0\r\n\r\n" >&3
  reply=$(cat <&3)
  echo "$reply" | tail -n 1
  echo "$reply" | head -n 1 | grep -q " 200"'
