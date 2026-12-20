#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
ANDROID_JAR=${ANDROID_JAR:-/root/workspace/framefit/local-sdk/android.jar}
LIBXPOSED="$ROOT/libs/libxposed-api-102.jar"
OUT=$(mktemp -d /tmp/localainotif-contract-test.XXXXXX)
trap 'rm -rf "$OUT"' EXIT

python3 - "$ROOT" "$OUT/sources.txt" <<'PY'
from pathlib import Path
import sys
root = Path(sys.argv[1])
out = Path(sys.argv[2])
sources = sorted(str(p) for p in (root / "src").rglob("*.java"))
sources.extend([
    str(root / "tests" / "PriorityShadeRevealTest.java"),
    str(root / "tests" / "DownloadRecoveryTest.java"),
    str(root / "tests" / "InferenceProviderContractTest.java"),
    str(root / "tests" / "LivePromptRepositoryContractTest.java"),
    str(root / "tests" / "TaskPromptLiveContractTest.java"),
    str(root / "tests" / "MiMoLiveWireContractTest.java"),
    str(root / "tests" / "PromptDeliveryLiveContractTest.java"),
    str(root / "tests" / "OnlineEditorContractTest.java"),
    str(root / "tests" / "OnlinePolicyContractTest.java"),
    str(root / "tests" / "ClassifierJsonContractTest.java"),
    str(root / "tests" / "OnlineClientContractTest.java"),
    str(root / "tests" / "OnlineRouterContractTest.java"),
    str(root / "tests" / "MiMoWorkerContractTest.java"),
    str(root / "tests" / "GlowSeedContractTest.java"),
    str(root / "tests" / "ReleaseVersionContractTest.java"),
    str(root / "tests" / "DaylightInkContractTest.java"),
    str(root / "tests" / "SpectrumInkContractTest.java"),
    str(root / "tests" / "MixedGroupSummaryContractTest.java"),
    str(root / "tests" / "NativeSummaryScopeContractTest.java"),
])
out.write_text("\n".join(sources) + "\n", encoding="utf-8")
PY

javac --release 17 \
  -proc:none -encoding UTF-8 \
  -cp "$ANDROID_JAR:$LIBXPOSED" \
  -d "$OUT/classes" \
  @"$OUT/sources.txt"

java -Xverify:all -cp "$OUT/classes:$ANDROID_JAR:$LIBXPOSED" \
  io.github.internetbugs.localainotif.DownloadRecoveryTest "$OUT/models"
java -Xverify:all -cp "$OUT/classes:$ANDROID_JAR:$LIBXPOSED" \
  io.github.internetbugs.localainotif.InferenceProviderContractTest
java -Xverify:all -cp "$OUT/classes:$ANDROID_JAR:$LIBXPOSED" io.github.internetbugs.localainotif.PriorityShadeRevealTest
java -Xverify:all -cp "$OUT/classes:$ANDROID_JAR:$LIBXPOSED" \
  io.github.internetbugs.localainotif.MiMoWorkerContractTest
java -Xverify:all -cp "$OUT/classes:$ANDROID_JAR:$LIBXPOSED" \
  io.github.internetbugs.localainotif.ReleaseVersionContractTest "$ROOT/AndroidManifest.xml"
java -Xverify:all -cp "$OUT/classes:$ANDROID_JAR:$LIBXPOSED" \
  io.github.internetbugs.localainotif.MixedGroupSummaryContractTest
java -Xverify:all -cp "$OUT/classes:$ANDROID_JAR:$LIBXPOSED" \
  io.github.internetbugs.localainotif.NativeSummaryScopeContractTest
java -Xverify:all -cp "$OUT/classes:$ANDROID_JAR:$LIBXPOSED" \
  io.github.internetbugs.localainotif.GlowSeedContractTest
java -Xverify:all -cp "$OUT/classes:$ANDROID_JAR:$LIBXPOSED" \
  io.github.internetbugs.localainotif.DaylightInkContractTest
java -Xverify:all -cp "$OUT/classes:$ANDROID_JAR:$LIBXPOSED" \
  io.github.internetbugs.localainotif.SpectrumInkContractTest
java -Xverify:all -cp "$OUT/classes:$ANDROID_JAR:$LIBXPOSED" \
  io.github.internetbugs.localainotif.LivePromptRepositoryContractTest "$OUT/live-store"
java -Xverify:all -cp "$OUT/classes:$ANDROID_JAR:$LIBXPOSED" \
  io.github.internetbugs.localainotif.TaskPromptLiveContractTest
java -Xverify:all -cp "$OUT/classes:$ANDROID_JAR:$LIBXPOSED" \
  io.github.internetbugs.localainotif.MiMoLiveWireContractTest
java -Xverify:all -cp "$OUT/classes:$ANDROID_JAR:$LIBXPOSED" \
  io.github.internetbugs.localainotif.PromptDeliveryLiveContractTest
java -Xverify:all -cp "$OUT/classes:$ANDROID_JAR:$LIBXPOSED" \
  io.github.internetbugs.localainotif.OnlineEditorContractTest
java -Xverify:all -cp "$OUT/classes:$ANDROID_JAR:$LIBXPOSED" \
  io.github.internetbugs.localainotif.OnlinePolicyContractTest "$OUT/online-store"

# The SDK's org.json is a stub. For the full offline transport suite supply a real implementation
# (org.json:json:20250517). Never download anything or contact an API from this script.
if [[ -n "${JSON_JAR:-}" ]]; then
  test -f "$JSON_JAR"
  for suite in ClassifierJsonContractTest OnlineClientContractTest OnlineRouterContractTest; do
    java -Xverify:all -cp "$OUT/classes:$JSON_JAR:$ANDROID_JAR:$LIBXPOSED" \
      "io.github.internetbugs.localainotif.$suite"
  done
else
  echo 'SKIP fake HTTP and end-to-end routing tests: set JSON_JAR to a JVM org.json jar'
fi
