#!/bin/bash
set -euo pipefail
SDK=/workspace/android-sdk
BT="$SDK/build-tools/34.0.0"
PLATFORM="$SDK/platforms/android-34/android.jar"
ROOT=/workspace/android
SRC="$ROOT/app/src/main"
OUT="$ROOT/build"
rm -rf "$OUT"
mkdir -p "$OUT/compiled" "$OUT/gen" "$OUT/classes"

python3 - <<'PY'
from PIL import Image, ImageDraw
import os
base = "/workspace/android/app/src/main/res"
os.makedirs(f"{base}/mipmap-mdpi", exist_ok=True)
os.makedirs(f"{base}/mipmap-xxhdpi", exist_ok=True)
os.makedirs(f"{base}/drawable", exist_ok=True)

def icon(size, path):
    im = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    m = size * 0.04
    d.rounded_rectangle([m, m, size - m, size - m], radius=size * 0.24, fill=(16, 20, 15, 255))
    d.rounded_rectangle([size * 0.22, size * 0.22, size * 0.78, size * 0.60], radius=size * 0.06, fill=(198, 245, 78, 255))
    d.rectangle([size * 0.40, size * 0.64, size * 0.60, size * 0.70], fill=(198, 245, 78, 255))
    d.rounded_rectangle([size * 0.30, size * 0.70, size * 0.70, size * 0.78], radius=size * 0.04, fill=(198, 245, 78, 255))
    im.save(path)

icon(48, f"{base}/mipmap-mdpi/ic_launcher.png")
icon(144, f"{base}/mipmap-xxhdpi/ic_launcher.png")
banner = Image.new("RGBA", (320, 180), (16, 20, 15, 255))
b = ImageDraw.Draw(banner)
b.rounded_rectangle([28, 36, 168, 128], radius=12, fill=(198, 245, 78, 255))
b.rectangle([78, 132, 118, 146], fill=(198, 245, 78, 255))
b.rounded_rectangle([48, 146, 148, 160], radius=4, fill=(198, 245, 78, 255))
banner.save(f"{base}/drawable/tv_banner.png")
PY

find "$SRC/res" -type f ! -name '*.png' -print0 | xargs -0 "$BT/aapt2" compile -o "$OUT/compiled"
find "$SRC/res" -type f -name '*.png' -print0 | xargs -0 "$BT/aapt2" compile -o "$OUT/compiled"

"$BT/aapt2" link \
  -I "$PLATFORM" \
  --manifest "$SRC/AndroidManifest.xml" \
  --java "$OUT/gen" \
  -o "$OUT/linked.apk" \
  --min-sdk-version 24 \
  --target-sdk-version 34 \
  --auto-add-overlay \
  "$OUT/compiled"/*.flat

javac --release 17 -classpath "$PLATFORM" -d "$OUT/classes" \
  $(find "$SRC/java" "$OUT/gen" -name '*.java')

"$BT/d8" --lib "$PLATFORM" --min-api 24 --output "$OUT" \
  $(find "$OUT/classes" -name '*.class')

python3 - <<PY
import zipfile
z = zipfile.ZipFile("$OUT/linked.apk", "a")
z.write("$OUT/classes.dex", "classes.dex")
z.close()
PY
"$BT/zipalign" -f -p 4 "$OUT/linked.apk" "$OUT/aligned.apk"

if [ ! -f "$ROOT/espejo.keystore" ]; then
  keytool -genkeypair -keystore "$ROOT/espejo.keystore" -storepass espejotv -keypass espejotv \
    -alias espejo -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Espejo TV, O=Espejo TV, C=ES"
fi

"$BT/apksigner" sign --ks "$ROOT/espejo.keystore" --ks-pass pass:espejotv \
  --key-pass pass:espejotv --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
  --out "$OUT/espejo-tv.apk" "$OUT/aligned.apk"
"$BT/apksigner" verify --verbose "$OUT/espejo-tv.apk"
mkdir -p /workspace/public /workspace/artifacts
cp "$OUT/espejo-tv.apk" /workspace/public/espejo-tv.apk
cp "$OUT/espejo-tv.apk" /workspace/artifacts/espejo-tv.apk
echo "APK_OK $(wc -c < "$OUT/espejo-tv.apk") bytes"
