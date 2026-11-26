#!/usr/bin/env bash
set -euo pipefail
NATIVE_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_ROOT="$(cd "$NATIVE_DIR/../../.." && pwd)"
DEPS_DIR="$PROJECT_ROOT/.local/large-native-deps"
NDK_DIR="${ANDROID_NDK_HOME:-$PROJECT_ROOT/.local/large-android-toolchain/android-ndk-r27d}"
CC="$NDK_DIR/toolchains/llvm/prebuilt/darwin-x86_64/bin/aarch64-linux-android30-clang"
LCMS_DIR="$DEPS_DIR/Little-CMS-lcms2.19"
OUT_DIR="$NATIVE_DIR/build/arm64-v8a"
mkdir -p "$OUT_DIR" "$DEPS_DIR"
if [[ ! -f "$DEPS_DIR/lcms2.19-github.tar.gz" ]]; then
  curl --fail --location 'https://codeload.github.com/mm2/Little-CMS/tar.gz/refs/tags/lcms2.19' -o "$DEPS_DIR/lcms2.19-github.tar.gz"
fi
python3 - "$NATIVE_DIR/dependencies.json" "$DEPS_DIR/lcms2.19-github.tar.gz" "$NATIVE_DIR" "$LCMS_DIR" <<'PY'
import hashlib,json,sys,tarfile
from pathlib import Path
manifest=json.loads(Path(sys.argv[1]).read_text())
archive=Path(sys.argv[2])
assert hashlib.sha256(archive.read_bytes()).hexdigest()==manifest['littlecms']['archive_sha256'], 'LittleCMS archive SHA differs'
root=Path(sys.argv[4])
if not root.exists():
 with tarfile.open(archive) as source:
  source.extractall(root.parent)
for file,expected in manifest['littlecms']['files'].items():
 assert hashlib.sha256((root/file).read_bytes()).hexdigest()==expected, file+' SHA differs'
for file,expected in manifest['pillow']['files'].items():
 assert hashlib.sha256((Path(sys.argv[3])/file).read_bytes()).hexdigest()==expected, file+' SHA differs'
PY
"$CC" -std=c11 -O2 -fPIC -shared -ffp-contract=off -fno-fast-math \
  -I"$NATIVE_DIR/shim" -I"$NATIVE_DIR/pillow" -I"$LCMS_DIR/include" \
  "$NATIVE_DIR/imaging_rgb.c" "$NATIVE_DIR/large_transform.c" "$NATIVE_DIR/jni_transform.c" \
  "$NATIVE_DIR/pillow/Mode.c" "$NATIVE_DIR/resample_parallel.c" "$NATIVE_DIR/pillow/Reduce.c" "$LCMS_DIR"/src/*.c \
  -Wl,--no-undefined -Wl,-z,max-page-size=16384 -ljnigraphics -lm \
  -o "$OUT_DIR/liblargenative.so"
shasum -a 256 "$OUT_DIR/liblargenative.so"
