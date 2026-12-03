#!/bin/bash
# LocalAiNotif build (no Gradle; aapt2 + javac + d8 + apksigner)
# Supports Windows Git Bash and Linux (GitHub Actions ubuntu-latest).
# Signs via SIGNING_CONFIG (or SIGNING_DIR/signing-backup.json).
# MIMO_ONLY=1 omits optional MNN/JNI assets; APPLICATION_ID builds an isolated dev variant.
set -euo pipefail

IS_WINDOWS=0
case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*) IS_WINDOWS=1 ;;
esac

norm_path() {
    if [ "$IS_WINDOWS" -eq 1 ]; then
        cygpath -am "$1"
    else
        printf '%s\n' "$1"
    fi
}

PROJECT_DIR="$(cd "$(dirname "$0")" && norm_path "$(pwd)")"
cd "$PROJECT_DIR"

if [ "$IS_WINDOWS" -eq 1 ]; then
    SDK_DEFAULT="/d/Android/Sdk"
    PY_DEFAULT="/d/Python312/python.exe"
    HOST_TAG="windows-x86_64"
    AAPT2_BIN="aapt2.exe"
    D8_BIN="d8.bat"
    ZIPALIGN_BIN="zipalign.exe"
    CXX_BIN="clang++.exe"
    CP_SEP=";"
    SIGNING_DIR_DEFAULT='D:/onedrive/安卓签名密钥/LocalAiNotif'
else
    SDK_DEFAULT="${ANDROID_HOME:-$HOME/Android/Sdk}"
    PY_DEFAULT="python3"
    case "$(uname -s)" in
        Darwin*) HOST_TAG="darwin-x86_64" ;;
        *) HOST_TAG="linux-x86_64" ;;
    esac
    AAPT2_BIN="aapt2"
    D8_BIN="d8"
    ZIPALIGN_BIN="zipalign"
    CXX_BIN="clang++"
    CP_SEP=":"
    SIGNING_DIR_DEFAULT=""
fi

SDK_DIR="$(norm_path "${ANDROID_SDK_ROOT:-$SDK_DEFAULT}")"
BUILD_TOOLS_VERSION="${BUILD_TOOLS_VERSION:-35.0.0}"
BUILD_TOOLS="$SDK_DIR/build-tools/$BUILD_TOOLS_VERSION"
PLATFORM_API="${PLATFORM_API:-36}"
ANDROID_JAR="$(norm_path "${ANDROID_JAR:-$SDK_DIR/platforms/android-$PLATFORM_API/android.jar}")"
AAPT_ANDROID_JAR="$(norm_path "${AAPT_ANDROID_JAR:-$ANDROID_JAR}")"
LIBXPOSED_JAR="$PROJECT_DIR/libs/libxposed-api-102.jar"
DIST_DIR="$(norm_path "${DIST_DIR:-$PROJECT_DIR/dist}")"
PY="${PYTHON:-$PY_DEFAULT}"
BASE_APPLICATION_ID="io.github.internetbugs.localainotif"
PERSONAL_APPLICATION_ID="io.github.gkeyes.localainotif"
APPLICATION_ID="${APPLICATION_ID:-$BASE_APPLICATION_ID}"
case "$APPLICATION_ID" in
    "$BASE_APPLICATION_ID") IDENTITY_SUFFIX="" ;;
    "$PERSONAL_APPLICATION_ID") IDENTITY_SUFFIX="-gkeyes" ;;
    *)
        echo "Unsupported APPLICATION_ID: $APPLICATION_ID" >&2
        echo "Supported values: $BASE_APPLICATION_ID, $PERSONAL_APPLICATION_ID" >&2
        exit 2
        ;;
esac
MIMO_ONLY="${MIMO_ONLY:-0}"
UNSIGNED_ONLY="${UNSIGNED_ONLY:-0}"
case "$MIMO_ONLY" in
    0|1) ;;
    *) echo "MIMO_ONLY must be 0 or 1" >&2; exit 2 ;;
esac
case "$UNSIGNED_ONLY" in
    0|1) ;;
    *) echo "UNSIGNED_ONLY must be 0 or 1" >&2; exit 2 ;;
esac
BUILD_TYPE="${BUILD_TYPE:-debug}"
VERSION="$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$PROJECT_DIR/AndroidManifest.xml")"
DEFAULT_APK_NAME="LocalAiNotif${IDENTITY_SUFFIX}-v${VERSION}"
if [ "$MIMO_ONLY" -eq 1 ]; then
    DEFAULT_APK_NAME+="-mimo-only"
fi
LINK_FLAGS=()
case "$BUILD_TYPE" in
    debug) LINK_FLAGS+=(--debug-mode); DEFAULT_APK_NAME+="-debug" ;;
    release) ;;
    *) echo "BUILD_TYPE must be debug or release" >&2; exit 2 ;;
esac
APK_NAME="${APK_NAME:-$DEFAULT_APK_NAME}"
BUILD_SUBDIR="build/$BUILD_TYPE"
BUILD_DIR="$PROJECT_DIR/$BUILD_SUBDIR"
USERHOME="${HOME:-${USERPROFILE:-$PROJECT_DIR}}"
MNN_DIR="$(norm_path "${MNN_DIR:-$USERHOME/tmp/MNN}")"
NDK_VERSION="${NDK_VERSION:-28.2.13676358}"
NDK_DIR="$(norm_path "${NDK_DIR:-$SDK_DIR/ndk/$NDK_VERSION}")"
NDK_POSIX="${NDK_POSIX:-$NDK_DIR}"
CXX="$NDK_DIR/toolchains/llvm/prebuilt/$HOST_TAG/bin/$CXX_BIN"
MNN_NATIVE_BUILD="$PROJECT_DIR/build/mnn-hexagon"
MNN_LIB="$(norm_path "${MNN_LIB:-$MNN_NATIVE_BUILD/libMNN.so}")"
MNN_LIB_DIR="$(dirname "$MNN_LIB")"
HEXAGON_OPS_DIR="$(norm_path "${HEXAGON_OPS_DIR:-$PROJECT_DIR/libs/hexagon}")"
JNI_OUT="$BUILD_DIR/jniLibs/arm64-v8a"
SOURCE_ROOT="$BUILD_DIR/variant-src"
MANIFEST_INPUT="$BUILD_DIR/AndroidManifest.xml"
XPOSED_META_DIR="$BUILD_DIR/META-INF/xposed"

rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex" "$DIST_DIR"
"$PY" "$PROJECT_DIR/tools/build/flavor_policy.py" prepare \
    --project-dir "$PROJECT_DIR" \
    --build-dir "$BUILD_DIR" \
    --application-id "$APPLICATION_ID" \
    --mimo-only "$MIMO_ONLY"

echo "[1/6] aapt2: compiling resources..."
"$BUILD_TOOLS/$AAPT2_BIN" compile --dir "$PROJECT_DIR/res" -o "$BUILD_DIR/res.zip"

echo "[2/6] aapt2: linking manifest..."
"$BUILD_TOOLS/$AAPT2_BIN" link \
    "${LINK_FLAGS[@]}" \
    -I "$AAPT_ANDROID_JAR" \
    --manifest "$MANIFEST_INPUT" \
    --java "$BUILD_DIR/gen" \
    -o "$BUILD_DIR/unsigned.unaligned.apk" \
    "$BUILD_DIR/res.zip"

echo "[3/6] javac: compiling sources..."
find "$SOURCE_ROOT" -name "*.java" | LC_ALL=C sort > "$BUILD_DIR/sources.txt"
javac --release 17 \
    -encoding UTF-8 \
    -cp "$ANDROID_JAR${CP_SEP}$LIBXPOSED_JAR" \
    -d "$BUILD_DIR/classes" \
    @"$BUILD_DIR/sources.txt" 2> "$BUILD_DIR/javac.err" || { cat "$BUILD_DIR/javac.err"; exit 1; }
cat "$BUILD_DIR/javac.err"

echo "[4/6] d8: dexing..."
find "$BUILD_SUBDIR/classes" -name "*.class" | LC_ALL=C sort > "$BUILD_DIR/classes.txt"
"$BUILD_TOOLS/$D8_BIN" \
    "--${BUILD_TYPE:-debug}" \
    --min-api 34 \
    --lib "$ANDROID_JAR" \
    --classpath "$LIBXPOSED_JAR" \
    --output "$BUILD_DIR/dex" \
    @"$BUILD_DIR/classes.txt"

echo "[4b/6] native: MNN + JNI wrapper..."
if [ "$MIMO_ONLY" -eq 1 ]; then
    echo "MIMO_ONLY=1: skipping bundled MNN/JNI libraries; Xiaomi MiMo remains the only usable backend."
else
if [ "$MNN_LIB" = "$MNN_NATIVE_BUILD/libMNN.so" ]; then
    CMAKE_ARGS=()
    CMAKE=cmake
    if [ "$IS_WINDOWS" -eq 1 ]; then
        CMAKE="$SDK_DIR/cmake/3.22.1/bin/cmake.exe"
        CMAKE_ARGS+=(-G Ninja "-DCMAKE_MAKE_PROGRAM=$SDK_DIR/cmake/3.22.1/bin/ninja.exe")
    fi
    "$CMAKE" -S "$MNN_DIR" -B "$MNN_NATIVE_BUILD" "${CMAKE_ARGS[@]}" \
        "-DCMAKE_PROJECT_INCLUDE=$PROJECT_DIR/jni/MnnHexagon.cmake" \
        "-DCMAKE_TOOLCHAIN_FILE=$NDK_DIR/build/cmake/android.toolchain.cmake" \
        -DANDROID_ABI=arm64-v8a -DANDROID_NATIVE_API_LEVEL=android-24 -DANDROID_STL=c++_shared \
        -DCMAKE_BUILD_TYPE=Release "-DCMAKE_SHARED_LINKER_FLAGS=-Wl,-z,max-page-size=16384" \
        -DMNN_HEXAGON=ON -DMNN_HEXAGON_APP_POWER_HOLD=ON -DMNN_USE_LOGCAT=ON \
        -DMNN_OPENCL=OFF -DMNN_VULKAN=ON -DMNN_VULKAN_IMAGE=OFF -DMNN_USE_SYSTEM_LIB=OFF \
        -DMNN_SEP_BUILD=OFF -DMNN_BUILD_SHARED_LIBS=ON -DMNN_BUILD_FOR_ANDROID_COMMAND=ON \
        -DMNN_BUILD_LLM=ON -DMNN_SUPPORT_TRANSFORMER_FUSE=ON -DMNN_ARM82=ON -DMNN_LOW_MEMORY=ON \
        -DMNN_OPENMP=OFF -DMNN_KLEIDIAI=OFF -DMNN_BUILD_DEMO=OFF -DMNN_LLM_BUILD_DEMO=OFF
    "$CMAKE" --build "$MNN_NATIVE_BUILD" --target MNN --parallel "${BUILD_JOBS:-8}"
fi
mkdir -p "$JNI_OUT"
"$PY" - "$MNN_LIB" <<'EOF'
import pathlib, sys
binary = pathlib.Path(sys.argv[1]).read_bytes()
if any(marker not in binary for marker in (
        b'enableLocalAiHexagonBody', b'localai_greedy_top1',
        b'LocalAiNotif: required Hexagon body op unavailable', b'vkCreateInstance')) or b'libOpenCL.so' in binary:
    sys.exit('libMNN.so must match the Hexagon and Vulkan build configuration.')
EOF
cp "$HEXAGON_OPS_DIR/libMNN_htpops.so" "$HEXAGON_OPS_DIR"/libMNN_htpops_skelV[0-9][0-9].so "$JNI_OUT/"
"$PY" "$PROJECT_DIR/tools/hexagon/verify.py" "$JNI_OUT"
"$CXX" --target=aarch64-linux-android24 -std=c++17 -O2 -fPIC -shared \
    -I "$MNN_DIR/include" -I "$MNN_DIR/source" -I "$MNN_DIR/express" \
    -I "$MNN_DIR/schema/current" -I "$MNN_DIR/3rd_party/flatbuffers/include" \
    -I "$MNN_DIR/3rd_party/half" -I "$MNN_DIR/transformers/llm/engine/include" \
    -I "$BUILD_DIR/generated-native" \
    "$PROJECT_DIR/jni/localai_llm_jni.cpp" \
    -L "$MNN_LIB_DIR" -lMNN -ldl \
    "-Wl,-z,max-page-size=16384" -Wl,--no-undefined \
    -o "$JNI_OUT/liblocalai_llm.so" || exit 1
cp "$MNN_LIB" "$JNI_OUT/libMNN.so"
CXX_SHARED="$(find "$NDK_POSIX/toolchains/llvm/prebuilt/$HOST_TAG/sysroot/usr/lib" -name libc++_shared.so -path '*aarch64-linux-android*' | head -1)"
[ -n "$CXX_SHARED" ] || CXX_SHARED="$(find "$NDK_POSIX" -name libc++_shared.so -path '*aarch64*' | head -1)"
[ -n "$CXX_SHARED" ] || { echo "libc++_shared.so not found in NDK" >&2; exit 1; }
cp "$CXX_SHARED" "$JNI_OUT/"
ls -la "$JNI_OUT"
fi

echo "[5/6] packaging APK..."
"$PY" - "$BUILD_DIR" "$XPOSED_META_DIR" <<'EOF'
import sys, zipfile, os
bd = sys.argv[1]
xposed_dir = sys.argv[2]
apk = os.path.join(bd, 'unsigned.unaligned.apk')
dex_dir = os.path.join(bd, 'dex')
dex_files = sorted(f for f in os.listdir(dex_dir) if f.endswith('.dex'))
if not dex_files:
    sys.exit('ERROR: no .dex files produced by d8')
with zipfile.ZipFile(apk, 'a') as z:
    for f in dex_files:
        z.write(os.path.join(dex_dir, f), f)
    jni = os.path.join(bd, 'jniLibs')
    if os.path.isdir(jni):
        for root, _, fs in os.walk(jni):
            for f in sorted(fs):
                full = os.path.join(root, f)
                z.write(full, 'lib/arm64-v8a/' + f, compress_type=zipfile.ZIP_STORED)
    for root, _, files in os.walk(xposed_dir):
        for f in sorted(files):
            full = os.path.join(root, f)
            rel = os.path.relpath(full, xposed_dir).replace('\\', '/')
            z.write(full, 'META-INF/xposed/' + rel)
print('apk entries:', [i.filename for i in zipfile.ZipFile(apk).infolist()])
EOF

echo "[6/6] zipalign + sign..."
if [ "$MIMO_ONLY" -eq 1 ]; then
    "$BUILD_TOOLS/$ZIPALIGN_BIN" -f 4 \
        "$BUILD_DIR/unsigned.unaligned.apk" "$BUILD_DIR/aligned.apk"
else
    "$BUILD_TOOLS/$ZIPALIGN_BIN" -f -P 16 4 \
        "$BUILD_DIR/unsigned.unaligned.apk" "$BUILD_DIR/aligned.apk"
fi
if [ "$UNSIGNED_ONLY" -eq 1 ]; then
    CANDIDATE_APK="$DIST_DIR/$APK_NAME-unsigned.apk"
    cp -f "$BUILD_DIR/aligned.apk" "$CANDIDATE_APK"
    echo "Unsigned aligned candidate complete: $CANDIDATE_APK"
    exit 0
fi

APK="$DIST_DIR/$APK_NAME.apk"
SIGNING_DIR_INPUT="${SIGNING_DIR:-$SIGNING_DIR_DEFAULT}"
SIGNING_CONFIG_INPUT="${SIGNING_CONFIG:-${SIGNING_DIR_INPUT:+$SIGNING_DIR_INPUT/signing-backup.json}}"
APKSIGNER_JAR="${APKSIGNER_JAR:-$BUILD_TOOLS/lib/apksigner.jar}"
"$PY" - "$PROJECT_DIR" "$APPLICATION_ID" "$APKSIGNER_JAR" "$SIGNING_CONFIG_INPUT" \
    "$BUILD_DIR/aligned.apk" "$APK" <<'EOF'
import json, os, subprocess, sys

project_dir, application_id, apksigner_jar, config_path, aligned_apk, out_apk = sys.argv[1:7]
sys.path.insert(0, project_dir)
from tools.build.flavor_policy import (
    BASE_APPLICATION_ID,
    PolicyError,
    validate_rotation_config,
    verify_personal_signer_output,
)
if not os.path.isfile(apksigner_jar):
    sys.exit(f"ERROR: apksigner.jar not found at {apksigner_jar}")
if not os.path.isfile(config_path):
    sys.exit(
        f"ERROR: Signing config not found: {config_path}\n"
        "Set SIGNING_DIR or SIGNING_CONFIG to your signing-backup.json (never auto-generate a key)."
    )

with open(config_path, "r", encoding="utf-8") as f:
    cfg = json.load(f)

sdir = os.path.dirname(os.path.abspath(config_path))
ks_path = os.path.join(sdir, cfg["keystore"])
if not os.path.isfile(ks_path):
    sys.exit(f"ERROR: Release keystore missing: {ks_path}")

env = os.environ.copy()
env["LOCALAI_KS_PASS"] = cfg["store_password"]
env["LOCALAI_KEY_PASS"] = cfg.get("key_password", cfg["store_password"])

cmd = ["java", "-jar", apksigner_jar, "sign"]
try:
    has_rotation = validate_rotation_config(
        cfg, canonical=application_id == BASE_APPLICATION_ID
    )
except PolicyError as error:
    sys.exit(f"ERROR: {error}")
if has_rotation:
    lineage_path = os.path.join(sdir, cfg["lineage"])
    legacy_path = os.path.join(sdir, cfg["legacy_keystore"])
    if not os.path.isfile(lineage_path):
        sys.exit(f"ERROR: v3 signing lineage missing: {lineage_path}")
    if not os.path.isfile(legacy_path):
        sys.exit(f"ERROR: Legacy keystore for v3 rotation missing: {legacy_path}")
    env["LOCALAI_LEGACY_PASS"] = cfg["legacy_password"]
    cmd += [
        "--lineage", lineage_path,
        "--ks", legacy_path,
        "--ks-key-alias", cfg["legacy_alias"],
        "--ks-pass", "env:LOCALAI_LEGACY_PASS",
        "--key-pass", "env:LOCALAI_LEGACY_PASS",
        "--next-signer",
    ]

cmd += [
    "--ks", ks_path,
    "--ks-key-alias", cfg["key_alias"],
    "--ks-pass", "env:LOCALAI_KS_PASS",
    "--key-pass", "env:LOCALAI_KEY_PASS",
    "--out", out_apk,
    aligned_apk,
]

res = subprocess.run(cmd, env=env)
if res.returncode != 0:
    sys.exit(res.returncode)

ver = subprocess.run(
    ["java", "-jar", apksigner_jar, "verify", "-v", "--print-certs", out_apk],
    text=True,
    capture_output=True,
)
sys.stdout.write(ver.stdout)
sys.stderr.write(ver.stderr)
if ver.returncode != 0:
    sys.exit(ver.returncode)
try:
    verify_personal_signer_output(application_id, ver.stdout + "\n" + ver.stderr)
except PolicyError as error:
    sys.exit(f"ERROR: {error}")
EOF
echo "Build complete: $APK"
