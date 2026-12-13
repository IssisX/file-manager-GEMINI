#!/usr/bin/env bash
# Run only on a trusted owner-controlled device. Never commit the private key.
set -euo pipefail
umask 077
repo=IssisX/File-manager
if [[ $# != 3 || ( "$1" != --new && "$1" != --existing ) ]]; then
  echo 'Usage: bash tools/setup-signing.sh --new|--existing /private/path/keystore.p12 alias'
  exit 2
fi
mode="$1"; keystore="$2"; alias="$3"
command -v gh >/dev/null
command -v keytool >/dev/null
gh auth status >/dev/null
pinned="$(gh variable list --repo "$repo" --json name,value --jq '.[] | select(.name=="ANDROID_SIGNING_CERT_SHA256") | .value')"
existing="$(gh secret list --repo "$repo" --json name --jq '.[] | select(.name|startswith("ANDROID_KEY")) | .name')"
if [[ "$mode" == --new ]]; then
  [[ -z "$pinned" && -z "$existing" && ! -e "$keystore" ]] || { echo 'Existing signing identity or keystore; refusing to replace it'; exit 1; }
else
  [[ -f "$keystore" ]] || { echo 'Existing keystore not found'; exit 1; }
fi
if [[ -z "$pinned" && -n "$existing" ]]; then
  echo 'Signing secrets exist without a pinned certificate. Resolve manually before proceeding.'
  exit 1
fi
read -r -s -p 'Keystore password: ' STORE_PASSWORD; printf '\n'
[[ ${#STORE_PASSWORD} -ge 6 ]] || { echo 'Password must contain at least six characters'; exit 1; }
export STORE_PASSWORD
if [[ "$mode" == --new ]]; then
  read -r -s -p 'Confirm keystore password: ' confirm; printf '\n'
  [[ "$STORE_PASSWORD" == "$confirm" ]] || { echo 'Passwords differ'; exit 1; }
  unset confirm
  keytool -genkeypair -keystore "$keystore" -storetype PKCS12 -alias "$alias" \
    -storepass:env STORE_PASSWORD -keypass:env STORE_PASSWORD -keyalg RSA -keysize 3072 \
    -validity 10000 -dname 'CN=File Manager Release'
  KEY_PASSWORD="$STORE_PASSWORD"
else
  read -r -s -p 'Private key password (Enter if same): ' KEY_PASSWORD; printf '\n'
  KEY_PASSWORD="${KEY_PASSWORD:-$STORE_PASSWORD}"
fi
export KEY_PASSWORD
# Confirm the alias is a private key and the password can actually unlock it.
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"; unset STORE_PASSWORD KEY_PASSWORD' EXIT
LC_ALL=C keytool -importkeystore -noprompt -srckeystore "$keystore" -srcalias "$alias" \
  -srcstorepass:env STORE_PASSWORD -srckeypass:env KEY_PASSWORD \
  -destkeystore "$tmp/checked.p12" -deststoretype PKCS12 \
  -deststorepass:env STORE_PASSWORD -destkeypass:env STORE_PASSWORD >/dev/null
cert="$(LC_ALL=C keytool -list -v -keystore "$tmp/checked.p12" -alias "$alias" -storepass:env STORE_PASSWORD |
  awk '/SHA256:/{print $2;exit}' | tr -d ':' | tr '[:upper:]' '[:lower:]')"
[[ "$cert" =~ ^[a-f0-9]{64}$ ]] || { echo 'Could not read signing certificate'; exit 1; }
if [[ -n "$pinned" && "$pinned" != "$cert" ]]; then
  echo 'Keystore does not match pinned identity. Refusing to replace signing secrets.'
  exit 1
fi
if [[ -z "$pinned" ]]; then
  gh variable set ANDROID_SIGNING_CERT_SHA256 --repo "$repo" --body "$cert"
fi
base64 < "$keystore" | tr -d '\n' | gh secret set ANDROID_KEYSTORE_B64 --repo "$repo"
printf '%s' "$STORE_PASSWORD" | gh secret set ANDROID_KEYSTORE_PASSWORD --repo "$repo"
printf '%s' "$alias" | gh secret set ANDROID_KEY_ALIAS --repo "$repo"
printf '%s' "$KEY_PASSWORD" | gh secret set ANDROID_KEY_PASSWORD --repo "$repo"
echo "Signing identity configured: $cert"
echo 'Back up the original keystore and passwords securely. Never delete them.'
