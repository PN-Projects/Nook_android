#!/usr/bin/env bash
# Runs ./gradlew with the given arguments. If (and only if) the build failed because a plugin or dependency could not
# be DOWNLOADED (a transient repository or CDN error, or a "missing" result Gradle cached from an earlier failed
# attempt), it retries once with --refresh-dependencies. Real compile or test failures are never retried, and
# dependency verification (gradle/verification-metadata.xml) still applies to every artifact on the retry.
set -uo pipefail

log="$(mktemp)"
trap 'rm -f "$log"' EXIT

./gradlew "$@" 2>&1 | tee "$log"
status=${PIPESTATUS[0]}

# Dependency-verification failures (a checksum mismatch or an unknown artifact) are never retried: they can signal
# tampering, and they must fail loudly, not turn into a warning.
if [ "$status" -ne 0 ] && ! grep -qE "Dependency verification failed|verification-metadata" "$log" && grep -qE \
    "was not found in any of the following sources|Could not resolve all|Could not (GET|HEAD) |Read timed out|Connection reset|Remote host terminated" \
    "$log"; then
  echo "::warning title=Gradle::Dependency download failed; retrying once with --refresh-dependencies"
  sleep 20
  ./gradlew "$@" --refresh-dependencies 2>&1 | tee "$log"
  status=${PIPESTATUS[0]}
fi
exit "$status"
