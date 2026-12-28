# Vendored LiteRT-LM (since 2026-12-28)

StockSignal runs its on-device AI models (Gemma 4 E2B, Bonsai 2 4B, Bonsai 2 2B) through this module instead of
Google's `com.google.ai.edge.litertlm:litertlm-android` release (0.16.1 until 2026-12-28). The owner chose this (answer
51A): Google's releases can't run Bonsai's exact 2-bit files at a usable speed, and Bonsai is the point of offering
smaller models.

## What is here

| Path | What |
|---|---|
| `src/main/kotlin/com/google/ai/edge/litertlm/*.kt` | LiteRT-LM's Kotlin API, copied unchanged from google-ai-edge/LiteRT-LM at `a1aec81f627a3130865118b9cff8441ea1a9c1f6` (Apache-2.0, `LICENSE`) |
| `src/main/jniLibs/arm64-v8a/liblitertlm_jni.so` | Our Bazel build of that commit (36,351,088 bytes, sha256 `d471bd45b5707d7a4236…`), stripped |

Both come from `~/AndroidStudioProjects/gemma-lab/bonsai2` (Bonsai Bench 0.1.4, where they were proved on the owner's
Galaxy S21 FE). That repo's `AGENTS.md` ("LiteRT-LM source build") has the build. In short:
- LiteRT pinned to main `dbc2decd` (its 2-bit GPU support) and ML Drift to `e7f9a213`.
- YNNPACK built in with `enable_blockwise_quantization = true`: Bonsai's 2-bit weights run on the CPU about 9× faster
  than with LiteRT-LM's reference kernel. The app turns it on for every model (`LocalModelSpec.enableYnnpack`): with it
  off, Gemma 4 E2B took XNNPACK's path on the CPU and died with an illegal instruction (SIGILL, exit 132) on the
  emulator of an M4 Mac, whose virtual CPU reports SVE2 the Mac can't run; with it on, Gemma ran there at 67.9 / 71.7
  tokens a second (2026-12-28).
- NDK r28c, `--config=android_arm64`.

## What it costs

- **arm64 only.** Google's release also had an x86_64 library; on x86 emulators and Chromebooks the runtime now fails
  to load, and `LiteRtLlmRuntimeFactory` turns that into "the AI model is not usable on this device" instead of a crash.
  The APK is about 10.5 MB smaller (140.0 → 129.5 MB).
- **4 KB pages only.** The library's segments are aligned to 4 KB (Google's release is aligned to 16 KB). Phones with
  16 KB memory pages (some Android 15+ devices) can't load it, and Google Play flags 4 KB-aligned libraries for apps
  that target Android 15+. The owner's phone uses 4 KB pages. Rebuilding with `-Wl,-z,max-page-size=16384` fixes it but
  needs Bazel to download its dependencies again (ask the owner first).
- **No updates from Google.** A newer runtime means rebuilding (or switching back below).

## Switching back to Google's release

Once a Google release runs Bonsai's 2-bit `.litertlm` files on the GPU and with YNNPACK on the CPU (check each month;
see AGENTS.md "Owner reminders"):
1. In `app/build.gradle.kts` replace `implementation(project(":litertlm"))` with
   `implementation("com.google.ai.edge.litertlm:litertlm-android:<version>")` (0.17 and later were built with Kotlin
   2.4, so the app's Kotlin may need to move first).
2. Remove `include(":litertlm")` from `settings.gradle.kts`, then delete this folder.
3. Check the API the app uses (`data/translation/LocalLlmRuntime.kt`: `EngineConfig`, `benchmark`,
   `ExperimentalFlags.enableYnnpack`, `SpeculativeDecodingConfig`) and run the device tests with each model
   (`LocalModelDownloadLiveTest`).
