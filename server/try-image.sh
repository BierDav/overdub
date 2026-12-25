#!/usr/bin/env bash
# Starts an image of the server the way README.md says, and looks at it from outside.
# Needs Docker and curl: ./try-image.sh ghcr.io/bierdav/overdub-server:main
set -euo pipefail
image=${1:?Which image?}
name=overdub-try-$$
address=http://localhost:${PORT:-3999}
cookies=$(mktemp)

ok() { echo "ok: $1"; }
fail() {
  echo "FAILED: $1" >&2
  docker logs "$name" >&2 || true
  exit 1
}
clean_up() {
  set +e
  docker rm --force "$name"
  docker volume rm "$name"
  rm "$cookies"
} &> /dev/null
trap clean_up EXIT

ask() { curl --silent --show-error --fail --max-time 10 --cookie "$cookies" --cookie-jar "$cookies" "$address$1" "${@:2}"; }
json() { ask "$1" --header 'Content-Type: application/json' --data "$2"; }

start() {
  docker run --detach --name "$name" --publish "${address##*:}:3000" --volume "$name:/data" \
    --env OVERDUB_URL="$address" --env OVERDUB_ADMIN_TOKEN=try-it "$image" > /dev/null
  for _ in {1..60}; do
    if [ "$(ask /health 2> /dev/null)" = ok ]; then return; fi
    sleep 0.5
  done
  fail "it is not healthy after 30 seconds"
}

# Java ends with 143 after SIGTERM. With 137, Docker had to kill it.
stop() {
  docker stop --time 20 "$name" > /dev/null
  local code
  code=$(docker inspect --format '{{.State.ExitCode}}' "$name")
  [ "$code" = 143 ] || fail "it ended with $code after SIGTERM"
  docker rm "$name" > /dev/null
}

start
ok "it is healthy"
[ "$(docker exec "$name" id -u)" = 10001 ] || fail "it does not run as the user overdub"
ok "it runs without root"
command=$(docker exec "$name" cat /proc/1/cmdline | tr '\0' ' ')
[[ $command = *ExitOnOutOfMemoryError* ]] || fail "it goes on without memory"
ok "it ends when its memory is full"

ask / | grep --quiet console.js || fail "there is no page"
ask / --head > /dev/null || fail "a monitor cannot ask for the head of the page"
# the console is one script, and WebAssembly that it loads by its hash
parts=$(ask /console.js | grep --only-matching --extended-regexp '[0-9a-f]{20}\.wasm' | sort --unique) || fail "there is no console"
for part in $parts; do
  ask "/$part" --output /dev/null --write-out '%{content_type}' | grep --quiet application/wasm || fail "$part is missing"
done
ok "it serves the web console"

if json /api/auth/token '{"name": "wrong"}' &> /dev/null; then fail "every token signs in"; fi
json /api/auth/token '{"name": "try-it"}' || fail "the admin token does not sign in"
json /api/apps '{"name": "Try it", "publicKey": ""}' | grep --quiet '"id":"try-it"' || fail "no app can be made"
ok "the admin token signs in and makes an app"

stop
ok "it stops on SIGTERM"
start
ask /api/apps/try-it | grep --quiet '"name":"Try it"' || fail "the app is gone"
ok "another container with the same volume has the app, and the session"
stop
