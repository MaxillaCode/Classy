#!/usr/bin/env bash
# Builds app/libs/extension-{ffmpeg,flac,opus}-release.aar: the FFmpeg (ALAC, AC-3, E-AC-3), FLAC and Opus
# decoder extensions of ExoPlayer 2.13.3, for armeabi-v7a (the only ABI the app packages).
#
#   tools/exoplayer_extensions/build.sh <work dir>
#
# Downloads the pinned sources into <work dir> (checked with SHA-256), builds the native
# libraries with NDK r21e (the last NDK line that targets API 16, as ExoPlayer 2.13 does) and the
# Java classes with javac against the ExoPlayer 2.13.3 jars that Gradle already downloaded for the
# app, then writes the three .aar files into app/libs. Run ./gradlew assembleY2Release once before,
# so the jars are in ~/.gradle. See docs/exoplayer-extensions.md.
set -euo pipefail

EXOPLAYER_TAG=r2.13.3
FFMPEG=ffmpeg-4.4.5      # newest FFmpeg the 2.13.3 glue builds with (5.0 removed APIs it calls)
FFMPEG_SHA256=f9514e0d3515aee5a271283df71636e1d1ff7274b15853bcd84e144be416ab07
FFMPEG_DECODERS=(alac ac3 eac3)   # the formats Android 4.x cannot decode itself; FLAC and Opus have their own extensions
FLAC=flac-1.4.3
FLAC_SHA256=6c58e69cd22348f441b861092b825e591d0b822e106de6eb0ee4d05d27205b70
OPUS=opus-1.5.2
OPUS_SHA256=65c1d2f78b9f2fb20082c38cbe47c951ad5839345876e46941612ee87f9a7ce1

HERE="$(cd "$(dirname "$0")" && pwd)"
APP="$(cd "$HERE/../.." && pwd)/app"
WORK="$(mkdir -p "${1:?usage: build.sh <work dir>}" && cd "$1" && pwd)"
NDK="${NDK_PATH:-$HOME/Android/android-ndk-r21e}"
SDK="${ANDROID_HOME:-$HOME/Android/Sdk}"
JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-17-openjdk}"
grep -q 'Pkg.Revision = 21\.' "$NDK/source.properties" || { echo "NDK r21 needed at $NDK (set NDK_PATH)"; exit 1; }
TOOLS="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
JOBS="$(nproc)"

fetch() { # url file sha256: kept only when the checksum matches, so a broken download is fetched again
  if [ -f "$WORK/$2" ] && echo "$3  $WORK/$2" | sha256sum -c --status 2> /dev/null; then return; fi
  rm -f "$WORK/$2" "$WORK/$2.part"
  curl -sSfL -o "$WORK/$2.part" "$1" && echo "$3  $WORK/$2.part" | sha256sum -c --quiet \
    || { rm -f "$WORK/$2.part"; echo "download of $1 failed or does not match its SHA-256"; exit 1; }
  mv "$WORK/$2.part" "$WORK/$2"
}

cd "$WORK"
[ -d exoplayer ] || git clone -q --depth 1 --branch "$EXOPLAYER_TAG" https://github.com/google/ExoPlayer.git exoplayer
fetch "https://ffmpeg.org/releases/$FFMPEG.tar.xz" "$FFMPEG.tar.xz" "$FFMPEG_SHA256"
fetch "https://downloads.xiph.org/releases/flac/$FLAC.tar.xz" "$FLAC.tar.xz" "$FLAC_SHA256"
fetch "https://downloads.xiph.org/releases/opus/$OPUS.tar.gz" "$OPUS.tar.gz" "$OPUS_SHA256"
EXT="$WORK/exoplayer/extensions"

# ---- FFmpeg: static libavcodec / libswresample / libavutil, then the JNI library ----
JNI="$EXT/ffmpeg/src/main/jni"
# Surround sound (AC-3, E-AC-3) is mixed to stereo by the decoder: the player has two channels
if ! grep -q request_channel_layout "$JNI/ffmpeg_jni.cc"; then
  [ "$(grep -c '^ *context->request_sample_fmt =$' "$JNI/ffmpeg_jni.cc")" = 1 ] || { echo "ffmpeg_jni.cc is not as expected"; exit 1; }
  sed -i 's|^\( *\)context->request_sample_fmt =$|\1context->request_channel_layout = AV_CH_LAYOUT_STEREO;\n&|' "$JNI/ffmpeg_jni.cc"
fi
rm -rf "$JNI/ffmpeg" && mkdir "$JNI/ffmpeg" && tar -xf "$FFMPEG.tar.xz" -C "$JNI/ffmpeg" --strip-components=1
DECODERS=""; for d in "${FFMPEG_DECODERS[@]}"; do DECODERS="$DECODERS --enable-decoder=$d"; done
(cd "$JNI/ffmpeg" && ./configure \
  --libdir=android-libs/armeabi-v7a --arch=arm --cpu=armv7-a --target-os=android \
  --cross-prefix="$TOOLS/armv7a-linux-androideabi16-" \
  --nm="$TOOLS/arm-linux-androideabi-nm" --ar="$TOOLS/arm-linux-androideabi-ar" \
  --ranlib="$TOOLS/arm-linux-androideabi-ranlib" --strip="$TOOLS/arm-linux-androideabi-strip" \
  --extra-cflags="-march=armv7-a -mfloat-abi=softfp" --extra-ldflags="-Wl,--fix-cortex-a8" \
  --enable-static --disable-shared --disable-doc --disable-programs --disable-everything \
  --disable-avdevice --disable-avformat --disable-swscale --disable-postproc --disable-avfilter \
  --disable-symver --disable-avresample --enable-swresample --extra-ldexeflags=-pie $DECODERS \
  > configure.log \
  && sed -i 's|^#define FFMPEG_CONFIGURATION .*|#define FFMPEG_CONFIGURATION "'"$DECODERS"'"|' config.h \
  && make -j"$JOBS" > make.log && make install-libs > /dev/null)
rm -rf "$JNI/build" && cmake -S "$JNI" -B "$JNI/build" -G Ninja -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=armeabi-v7a -DANDROID_PLATFORM=android-16 -DANDROID_STL=c++_static > "$JNI/cmake.log"
ninja -C "$JNI/build" >> "$JNI/cmake.log"
mkdir -p "$EXT/ffmpeg/src/main/libs/armeabi-v7a" && cp "$JNI/build/libffmpegJNI.so" "$EXT/ffmpeg/src/main/libs/armeabi-v7a/"

# ---- FLAC ----
JNI="$EXT/flac/src/main/jni"
rm -rf "$JNI/flac" && mkdir "$JNI/flac" && tar -xf "$FLAC.tar.xz" -C "$JNI/flac" --strip-components=1
cp "$HERE/flac_sources.mk" "$JNI/flac_sources.mk"
sed -i "s/-DPACKAGE_VERSION=\"[0-9.]*\"/-DPACKAGE_VERSION=\"${FLAC#flac-}\"/" "$JNI/Android.mk"
(cd "$JNI" && "$NDK/ndk-build" -B APP_ABI=armeabi-v7a -j"$JOBS" > ndk-build.log)

# ---- Opus ----
JNI="$EXT/opus/src/main/jni"
rm -rf "$JNI/libopus" && mkdir "$JNI/libopus" && tar -xf "$OPUS.tar.gz" -C "$JNI/libopus" --strip-components=1
cp "$HERE/libopus.mk" "$JNI/libopus.mk"
(cd "$JNI" && ./convert_android_asm.sh > /dev/null \
  && "$NDK/ndk-build" -B APP_ABI=armeabi-v7a OPUS_VERSION="${OPUS#opus-}" -j"$JOBS" > ndk-build.log)

# ---- Java classes and the .aar files ----
jar_of() { # the newest cached file of a Maven module, as a jar
  local f; f="$(find "$HOME/.gradle/caches/modules-2/files-2.1/$1/$2" -name "$2-$3.$4" | head -1)"
  [ -n "$f" ] || { echo "$1:$2:$3 is not in the Gradle cache: run ./gradlew assembleY2Release first"; exit 1; }
  if [ "$4" = aar ]; then mkdir -p "$WORK/cp/$2" && unzip -qo "$f" classes.jar -d "$WORK/cp/$2" && echo "$WORK/cp/$2/classes.jar"; else echo "$f"; fi
}
CP="$SDK/platforms/android-35/android.jar"
CP="$CP:$(jar_of com.google.android.exoplayer exoplayer-common 2.13.3 aar)"
CP="$CP:$(jar_of com.google.android.exoplayer exoplayer-core 2.13.3 aar)"
CP="$CP:$(jar_of com.google.android.exoplayer exoplayer-extractor 2.13.3 aar)"
CP="$CP:$(jar_of androidx.annotation annotation 1.1.0 jar)"
CP="$CP:$(jar_of org.checkerframework checker-qual 3.33.0 jar)"

for name in ffmpeg flac opus; do
  src="$EXT/$name/src/main"
  out="$WORK/aar-$name"
  rm -rf "$out" && mkdir -p "$out/classes" "$out/jni/armeabi-v7a"
  "$JAVA_HOME/bin/javac" -nowarn -source 8 -target 8 -encoding UTF-8 -cp "$CP" -d "$out/classes" \
    $(find "$src/java" -name '*.java') 2> "$out/javac.log" || { cat "$out/javac.log"; exit 1; }
  (cd "$out/classes" && "$JAVA_HOME/bin/jar" cf ../classes.jar .)
  cp "$src/AndroidManifest.xml" "$out/AndroidManifest.xml"
  cp "$EXT/$name/proguard-rules.txt" "$out/proguard.txt"
  : > "$out/R.txt"
  cp "$src/libs/armeabi-v7a/"*.so "$out/jni/armeabi-v7a/"
  "$TOOLS/arm-linux-androideabi-strip" --strip-unneeded "$out/jni/armeabi-v7a/"*.so
  aar="$APP/libs/extension-$name-release.aar"   # replaced only when the new one is complete
  rm -f "$aar.part"
  (cd "$out" && zip -qrX "$aar.part" AndroidManifest.xml R.txt proguard.txt classes.jar jni) \
    || { rm -f "$aar.part"; echo "could not write $aar"; exit 1; }
  mv "$aar.part" "$aar"
  echo "wrote app/libs/extension-$name-release.aar"
done
