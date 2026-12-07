#!/usr/bin/env bash
# Generates disposable, non-distributable APKs. Never pass a production signing key.
set -euo pipefail
umask 077
: "${ANDROID_SDK_ROOT:?Set ANDROID_SDK_ROOT}"
tools="${SPD_TEST_BUILD_TOOLS:-$ANDROID_SDK_ROOT/build-tools/35.0.0}"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
for alias in trusted other debug; do
  dn="CN=SPD Synthetic $alias"
  if [[ "$alias" == debug ]]; then dn='CN=Android Debug,O=Android,C=US'; fi
  keytool -genkeypair -keystore "$work/$alias.p12" -storetype PKCS12     -storepass fixture-only -keypass fixture-only -alias "$alias" -dname "$dn"     -keyalg RSA -keysize 2048 -validity 30 >/dev/null 2>&1
done
mkdir -p "$work/native/lib/arm64-v8a"
printf 'synthetic fixture payload' > "$work/native/lib/arm64-v8a/libfixture.so"
make_apk() {
  local name="$1" code="$2" package="$3" signer="$4" debug="$5"
  cat > "$work/AndroidManifest.xml" <<XML
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$package"
    android:versionCode="$code" android:versionName="1.0.$code">
    <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="35"/>
    <application android:debuggable="$debug" android:label="Synthetic test"/>
</manifest>
XML
  "$tools/aapt2" link -I "$ANDROID_SDK_ROOT/platforms/android-35/android.jar" \
    --manifest "$work/AndroidManifest.xml" -o "$work/unsigned.apk"
  (cd "$work/native" && zip -q "$work/unsigned.apk" lib/arm64-v8a/libfixture.so)
  "$tools/apksigner" sign --ks "$work/$signer.p12" --ks-pass pass:fixture-only \
    --out "$work/$name.apk" "$work/unsigned.apk"
}
make_apk first 10 io.spdvpn.android trusted false
make_apk next 11 io.spdvpn.android trusted false
make_apk wrong-package 12 io.spdvpn.android.authqa trusted false
make_apk wrong-signer 12 io.spdvpn.android other false
make_apk debug 12 io.spdvpn.android debug true
make_apk debug-manifest 12 io.spdvpn.android trusted true
make_apk downgrade 9 io.spdvpn.android trusted false
printf 'not an APK' > "$work/corrupt.apk"
cp "$work/first.apk" "$work/tampered.apk"
(cd "$work" && zip -q tampered.apk corrupt.apk)
"$tools/apksigner" verify --print-certs "$work/first.apk" |
  awk '/Signer #1 certificate SHA-256 digest:/ {print $NF}' > "$work/fingerprint"
export SPD_TEST_APK_FIXTURES="$work" SPD_TEST_BUILD_TOOLS="$tools"
./gradlew test buildFatJar --offline
python3 tools/apk/https-smoke.py
