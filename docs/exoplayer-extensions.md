# ExoPlayer decoder extensions

`app/libs/` holds three decoder extensions of ExoPlayer 2.13.3, the version the app plays music with:

| File | Native library | Decodes | Built from |
| --- | --- | --- | --- |
| `extension-ffmpeg-release.aar` | `libffmpegJNI.so` | ALAC (`.m4a` Apple Lossless), AC-3 and E-AC-3 (Dolby Digital, Dolby Digital Plus; surround mixed to stereo) | FFmpeg 4.4.5, only these decoders |
| `extension-flac-release.aar` | `libflacJNI.so` | FLAC | libFLAC 1.4.3 |
| `extension-opus-release.aar` | `libopusV2JNI.so` | Opus | libopus 1.5.2 (fixed point) |

Android 4.2 and 4.4 cannot decode these formats themselves. `AudioPlayerManager.audioRenderersFactory` sets `EXTENSION_RENDERER_MODE_PREFER`, so `DefaultRenderersFactory` finds the extension renderers by reflection and tries them before the platform decoders (the ProGuard rules in each `.aar` keep those classes). Only `armeabi-v7a` is built: the app packages no other ABI.

## Rebuilding

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk ANDROID_HOME=~/Android/Sdk
./gradlew assembleY2Release
tools/exoplayer_extensions/build.sh /tmp/exoplayer-extensions
```

The first `./gradlew` run fills the Gradle cache with the ExoPlayer 2.13.3 jars that the extension classes are compiled against. The script then:

1. clones ExoPlayer at tag `r2.13.3` and downloads the FFmpeg, FLAC and Opus release tarballs, checking each against the SHA-256 pinned at the top of the script;
2. builds FFmpeg's static libraries with only the decoders of `FFMPEG_DECODERS`, then `libffmpegJNI.so` with CMake;
3. builds `libflacJNI.so` and `libopusV2JNI.so` with `ndk-build`, using `flac_sources.mk` and `libopus.mk` from this folder (the ones in the ExoPlayer tree list the source files of the older library versions);
4. compiles each extension's Java sources with `javac -source 8 -target 8`, and zips them with the stripped library, the extension's manifest and its ProGuard rules into `app/libs/extension-<name>-release.aar`.

It needs NDK r21e (`~/Android/android-ndk-r21e`, or set `NDK_PATH`): newer NDKs no longer target API 16, and the Y1 runs API 17. CMake and Ninja must be on the `PATH`.

## Versions

- FFmpeg 4.4 is the newest line the 2.13.3 JNI glue builds with: FFmpeg 5.0 removed `avcodec_register_all` and the old channel layout fields it uses.
- To add an FFmpeg decoder, add its name to `FFMPEG_DECODERS` in the script. The renderer only takes the formats that `FfmpegLibrary.getCodecName` maps from a MIME type to a decoder name (AAC, MP3, AC-3, E-AC-3, TrueHD, DTS, Vorbis, Opus, AMR, FLAC, ALAC, PCM A-law and µ-law in r2.13.3), so a decoder for any other format also needs that Java mapping changed. The script compiles the class from its ExoPlayer clone in the work directory, so do not only edit it there: add the change as a patch file in `tools/exoplayer_extensions/` and make the script apply it right after the clone. No patch is needed for the current decoders.
- To move to a newer FLAC or Opus release, change the version and its SHA-256 in the script, then check that the source lists in `flac_sources.mk` and `libopus.mk` still match the release's own `Makefile.am` / `opus_sources.mk`.

After a rebuild, build the app again (the first build still has the old extensions), install it on the player, and play a FLAC, an Opus and an ALAC file.
