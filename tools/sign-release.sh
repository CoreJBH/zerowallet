#!/usr/bin/env bash
# Sign an unsigned release APK and refuse any key but the one earlier releases used.
#
#   tools/sign-release.sh UNSIGNED.apk OUTPUT_DIR
#
# The key comes from four environment variables, never from an argument:
#   KEYSTORE_BASE64  KEYSTORE_PASSWORD  KEY_ALIAS  KEY_PASSWORD
# release.env holds the public facts: the file name and the certificate that has to come out.
# Android installs an update only when that certificate stays the same, so a file signed with
# another key is thrown away here instead of being published.
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
# shellcheck source=/dev/null
. "$root/release.env"

unsigned="${1:?usage: tools/sign-release.sh UNSIGNED.apk OUTPUT_DIR}"
out="${2:?usage: tools/sign-release.sh UNSIGNED.apk OUTPUT_DIR}"
expected="${EXPECTED_SIGNER:-$SIGNER_SHA256}"

missing=""
for name in KEYSTORE_BASE64 KEYSTORE_PASSWORD KEY_ALIAS KEY_PASSWORD; do
  [ -n "${!name:-}" ] || missing="$missing ${SECRET_PREFIX}_${name}"
done
if [ -n "$missing" ]; then
  echo "::error::Release signing is not configured. Missing secrets:$missing"
  exit 1
fi

tools_dir="$(find "$ANDROID_HOME/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -1)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
umask 077
printf '%s' "$KEYSTORE_BASE64" | base64 -d > "$work/key"
unset KEYSTORE_BASE64

badging="$("$tools_dir/aapt2" dump badging "$unsigned")"
version="$(sed -n "s/^package:.* versionName='\([^']*\)'.*/\1/p" <<<"$badging")"
code="$(sed -n "s/^package:.* versionCode='\([^']*\)'.*/\1/p" <<<"$badging")"
[[ "$version" =~ ^[0-9]+(\.[0-9]+)+$ && "$code" =~ ^[0-9]+$ ]] || {
  echo "::error::Could not read the version from the APK."; exit 1; }

name="${APK_NAME//@VERSION@/$version}"
name="${name//@CODE@/$code}"

"$tools_dir/zipalign" -P 16 -f 4 "$unsigned" "$work/$name"
"$tools_dir/apksigner" sign \
  --ks "$work/key" --ks-key-alias "$KEY_ALIAS" \
  --ks-pass env:KEYSTORE_PASSWORD --key-pass env:KEY_PASSWORD \
  --v4-signing-enabled false \
  "$work/$name"

signers="$("$tools_dir/apksigner" verify --print-certs "$work/$name" |
  sed -n 's/.*certificate SHA-256 digest: *\([0-9a-f]\{64\}\).*/\1/p' | sort -u)"
if [ "$signers" != "$expected" ]; then
  echo "::error::This is not the release key: the certificate differs from the published releases."
  exit 1
fi

mkdir -p "$out"
install -m 644 "$work/$name" "$out/$name"
(cd "$out" && sha256sum "$name" > SHA256SUMS.txt && cat SHA256SUMS.txt)
if [ -n "${GITHUB_OUTPUT:-}" ]; then
  { echo "tag=v$version"; echo "apk=$name"; } >> "$GITHUB_OUTPUT"
fi
echo "Signed $name with the same certificate as the earlier releases."
