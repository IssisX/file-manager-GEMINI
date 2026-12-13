#!/usr/bin/env bash
set -Eeuo pipefail
umask 077
# Never trace commands or print tool stderr: diagnostics name checks, not secret values.
set +x
stage="initialization"
fail() { printf '::error::Signing failed: %s\n' "$1" >&2; exit 1; }
trap 'rc=$?; printf "::error::Signing failed during %s (exit %s)\n" "$stage" "$rc" >&2' ERR

stage="required signing configuration"
[[ -n "${KEYSTORE_B64:-}" ]] || fail "ANDROID_KEYSTORE_B64 is missing"
[[ -n "${KEYSTORE_PASSWORD:-}" ]] || fail "ANDROID_KEYSTORE_PASSWORD is missing"
[[ -n "${KEY_ALIAS:-}" ]] || fail "ANDROID_KEY_ALIAS is missing"
[[ -n "${KEY_PASSWORD:-}" ]] || fail "ANDROID_KEY_PASSWORD is missing"
[[ -n "${EXPECTED_CERT:-}" ]] || fail "ANDROID_SIGNING_CERT_SHA256 is missing"
expected="$(printf '%s' "$EXPECTED_CERT" | tr -d ':[:space:]' | tr '[:upper:]' '[:lower:]')"
[[ "$expected" =~ ^[a-f0-9]{64}$ ]] || fail "Pinned SHA-256 must contain 64 hex digits"
echo "PASS: signing configuration present; SHA-256 pin has valid format"

stage="Android build-tools discovery"
sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
[[ -n "$sdk" && -d "$sdk/build-tools" ]] || fail "Android SDK build-tools directory is unavailable"
signer="$(find -L "$sdk/build-tools" -type f -name apksigner -print 2>/dev/null | sort -V | tail -n 1)" || fail "Could not enumerate Android build-tools"
[[ -n "$signer" && -x "$signer" ]] || fail "apksigner not found or not executable"
align="$(dirname "$signer")/zipalign"
aapt="$(dirname "$signer")/aapt"
[[ -x "$align" ]] || fail "zipalign not executable in selected build-tools"
[[ -x "$aapt" ]] || fail "aapt not executable in selected build-tools"
command -v keytool >/dev/null || fail "JDK keytool not found"
echo "PASS: Android signing and inspection tools available"

stage="unsigned APK discovery"
unsigned=app/build/outputs/apk/release/app-release-unsigned.apk
[[ -s "$unsigned" ]] || fail "Unsigned release APK is missing or empty"
work="$(mktemp -d)" || fail "Could not allocate private signing directory"
trap 'rm -rf -- "$work"' EXIT

stage="keystore decoding"
printf '%s' "$KEYSTORE_B64" | base64 --decode > "$work/key.p12" 2>/dev/null || fail "Keystore secret is not valid base64"
[[ -s "$work/key.p12" ]] || fail "Decoded keystore is empty"
echo "PASS: existing keystore decoded"

stage="existing keystore certificate export"
keytool -exportcert -keystore "$work/key.p12" -alias "$KEY_ALIAS" \
    -storepass:env KEYSTORE_PASSWORD -file "$work/key.der" > "$work/keytool.log" 2>&1 \
    || fail "Could not export certificate from existing keystore; check store password, format and alias"
[[ -s "$work/key.der" ]] || fail "Keystore certificate export is empty"
key256="$(sha256sum "$work/key.der" | awk '{print $1}')"
key1="$(sha1sum "$work/key.der" | awk '{print $1}')"
[[ "$key256" == "$expected" ]] || fail "Existing keystore certificate does not match pinned SHA-256"
[[ "$key1" =~ ^[a-f0-9]{40}$ ]] || fail "Could not calculate existing certificate SHA-1"
echo "PASS: existing keystore certificate matches pinned SHA-256"

stage="unsigned APK alignment"
"$align" -P 16 -f 4 "$unsigned" "$work/aligned.apk" > "$work/align.log" 2>&1 \
    || fail "zipalign failed on unsigned APK"
echo "PASS: unsigned APK aligned"

stage="APK signing"
"$signer" sign --ks "$work/key.p12" --ks-key-alias "$KEY_ALIAS" \
    --ks-pass env:KEYSTORE_PASSWORD --key-pass env:KEY_PASSWORD \
    --out "$work/signed.apk" "$work/aligned.apk" > "$work/sign.log" 2>&1 \
    || fail "apksigner sign failed; check private-key password, alias and signing compatibility"
[[ -s "$work/signed.apk" ]] || fail "apksigner did not produce a signed APK"
echo "PASS: APK signed with existing key"

stage="APK signature and signer verification"
jar="$(dirname "$signer")/lib/apksigner.jar"
[[ -s "$jar" ]] || fail "Android build-tools apksigner library is missing"
command -v javac >/dev/null || fail "JDK javac not found"
javac -cp "$jar" -d "$work" tools/VerifyApk.java > "$work/verify-compile.log" 2>&1 \
    || fail "Could not compile Android APK certificate verifier"
if java -cp "$jar:$work" VerifyApk "$work/signed.apk" "$work/apk.der" > "$work/verify.log" 2>&1; then
    :
else
    rc=$?
    case "$rc" in
        2) fail "Android ApkVerifier rejected the signed APK" ;;
        3) fail "APK does not have exactly one verified signing certificate" ;;
        *) fail "Android APK certificate verification could not complete (exit $rc)" ;;
    esac
fi
[[ -s "$work/apk.der" ]] || fail "Verified APK certificate was not exported"
actual="$(sha256sum "$work/apk.der" | awk '{print $1}')"
actual1="$(sha1sum "$work/apk.der" | awk '{print $1}')"
[[ "$actual" == "$expected" && "$actual" == "$key256" ]] || fail "APK certificate does not match pinned release identity"
[[ "$actual1" == "$key1" ]] || fail "APK SHA-1 does not match existing keystore certificate"
echo "PASS: APK signature and both certificate fingerprints match existing key"

stage="signed APK alignment verification"
"$align" -c -P 16 4 "$work/signed.apk" > "$work/align-check.log" 2>&1 \
    || fail "Signed APK failed alignment verification"
echo "PASS: signed APK alignment verified"

stage="production application ID verification"
"$aapt" dump badging "$work/signed.apk" > "$work/badging.txt" 2>&1 \
    || fail "aapt could not inspect signed APK"
package="$(sed -n "s/^package: name='\([^']*\)'.*/\1/p" "$work/badging.txt")"
[[ "$package" == "com.issisx.filemanager.production" ]] || fail "Signed APK application ID is not com.issisx.filemanager.production"
"$aapt" dump xmltree "$work/signed.apk" AndroidManifest.xml > "$work/manifest.txt" 2>&1 \
    || fail "aapt could not inspect signed APK manifest"
grep -Eq 'android:authorities(\(0x[0-9a-fA-F]+\))?="com\.issisx\.filemanager\.production\.recovery"' "$work/manifest.txt" \
    || fail "Production FileProvider authority missing or incorrect"
echo "PASS: APK package $package and production FileProvider authority verified"

stage="release artifact publication"
mkdir -p release || fail "Could not create release output directory"
mv "$work/signed.apk" release/file-manager.apk || fail "Could not publish verified APK"
colon_sha1="$(printf '%s' "$actual1" | tr '[:lower:]' '[:upper:]' | sed 's/../&:/g;s/:$//')"
printf 'Package: %s\nSHA-1 certificate: %s\nSHA-256 certificate: %s\n' "$package" "$colon_sha1" "$actual" > release/signing-certificate.txt
(cd release && sha256sum file-manager.apk > SHA256SUMS) || fail "Could not create APK checksum"
cat release/signing-certificate.txt
echo "PASS: verified release artifact ready"
