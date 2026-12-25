#!/usr/bin/env bash
set -euo pipefail
NATIVE="$(cd "$(dirname "$0")" && pwd)"
export JAVA_HOME="$HOME/workspace/android-toolchain/jdk17"
export ANDROID_HOME="$HOME/workspace/android-tools/sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export GRADLE_OPTS="-Xmx768m -Duser.home=$HOME"
export PATH="$JAVA_HOME/bin:$PATH"
cd "$NATIVE"
"$HOME/workspace/android-toolchain/gradle-8.2.1/bin/gradle" assembleRelease --offline --no-daemon \
  --max-workers=1 -I "$HOME/workspace/android-toolchain/local-maven.init.gradle" --console=plain
VER="$(grep -o "versionName '[^']*'" app/build.gradle | head -1 | cut -d"'" -f2)"
mkdir -p releases "$HOME/workspace/your_files/flow-app"
cp app/build/outputs/apk/release/app-release.apk "releases/flow-v$VER.apk"
cp "releases/flow-v$VER.apk" "$HOME/workspace/your_files/flow-app/flow-v$VER.apk"
"$ANDROID_HOME/build-tools/34.0.0/apksigner" verify "releases/flow-v$VER.apk" && echo "sign OK"
"$ANDROID_HOME/build-tools/34.0.0/aapt2" dump badging "releases/flow-v$VER.apk" | sed -n '1,3p'
python3 - "releases/flow-v$VER.apk" <<'PY'
import sys,zipfile
z=zipfile.ZipFile(sys.argv[1]); names=z.namelist()
for need in ['assets/index.html','assets/manifest.webmanifest','assets/icon.png','assets/fonts/tajawal-700.woff2']:
    assert need in names, need
html=z.read('assets/index.html').decode()
for need in ['FlowNative','extractYouTube','bgRemove','__flowBack']:
    assert need in html, need
print('APK assets OK', len(names))
PY
ls -lh "releases/flow-v$VER.apk"; sha256sum "releases/flow-v$VER.apk"
