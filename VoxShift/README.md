# VoxShift AI — Real-Time Voice Conversion for Android (PUBG Mobile)

Production-oriented Android project (Kotlin + C++20/Oboe + Shizuku + ONNX Runtime Mobile) optimized for **Motorola Edge 30 Pro (Snapdragon 8 Gen 1 / SM8450, Adreno 730, Android 13/14 MyUX, No Root)**.

## Architecture
- **Shizuku Virtual Mic Routing (`UID 2000 / com.android.shell`):** Executes hidden `AudioPolicy` / `AudioMix` (`MIX_ROLE_INJECTOR`, `ROUTE_FLAG_LOOP_BACK`) inside [`AudioInjectorUserService`](app/src/main/java/com/voxshift/voicechanger/shizuku/AudioInjectorUserService.kt) using [`ShellContextWrapper`](app/src/main/java/com/voxshift/voicechanger/shizuku/ShellContextWrapper.kt) and streams S16LE mono PCM over a `ParcelFileDescriptor` pipe—zero memory injection into PUBG Mobile.
- **Native C++20 Oboe Engine:** Lock-free cache-line-aligned SPSC ring buffers ([`LockFreeRingBuffer.h`](app/src/main/cpp/LockFreeRingBuffer.h)), 82 Hz HPF, 3-band adaptive denoiser + optional RNNoise hook, hysteretic noise gate, pitch-synchronous dual-grain OLA shifter, F1/F2/F3 formant filter bank, dynamic de-esser, and soft-knee limiter.
- **AI Neural Inference (`VoiceConverter.kt`):** ONNX Runtime Mobile (`1.24.3`) with NNAPI FP16 + CPU/XNNPACK fallback, dynamic tensor binding for user-imported `vc_model.onnx` (RVC-lite / So-VITS-SVC) and optional `f0_model.onnx` (RMVPE-lite / CREPE-tiny), built-in YIN F0 fallback, and SOLA crossfading.
- **Overlay & Foreground Service:** `FOREGROUND_SERVICE_TYPE_MICROPHONE` service with `PARTIAL_WAKE_LOCK` and thermal monitoring, plus an ultra-lightweight native `View` floating bubble (`SYSTEM_ALERT_WINDOW`).

## Realistic Latency Expectations
- **Ultra-Low DSP Mode:** ~18–35 ms total (`< 25 ms` AAudio I/O + `~14 ms` pitch-synchronous shifter).
- **AI Neural Mode (ONNX):** ~150–320 ms total on SM8450 due to chunk context windows (`160 ms` hop + `20 ms` SOLA overlap). For Hexagon HTP V69 acceleration, swap to `com.microsoft.onnxruntime:onnxruntime-android-qnn:1.24.3` in `app/build.gradle.kts`.

## Build Requirements
- Android Studio with **JDK 17+**, **SDK 35**, **NDK `27.2.12479018`**, and **CMake `3.22.1`**.
- Open `VoxShift/` as an Android Studio project and build `app` (`arm64-v8a`).
- Optional: place `librnnoise.a` and `rnnoise.h` under `app/src/main/cpp/third_party/rnnoise/` to enable RNNoise automatically.
- Models are not bundled in git; import quantized `.onnx` weights in-app using **Import VC / Import F0**.

## Device Setup (No Root)
1. Enable **Wireless Debugging** and start **Shizuku**.
2. Open **VoxShift AI**, grant mic/notification permissions, and tap **Authorize** on the Shizuku card.
3. Tap **MyUX Battery** and set battery usage to **Unrestricted**.
4. Test with wired/USB-C headphones using **Hear Yourself**, enable **Game Bubble**, and launch PUBG Mobile. Toggle **Mute physical mic bleed** only if teammates hear raw mic leakage.

## Notes on Host Verification
- `DspProcessor.cpp`, `LockFreeRingBuffer.h`, `AudioEngine.cpp` (stubbed Oboe header), and `NativeBridge.cpp` (JDK `jni.h`) were verified with `clang++ -std=c++20 -O2 -fno-exceptions -fno-rtti -Wall -Wextra -Werror`.
- Full APK build was not run in this environment because Android NDK `27.2.12479018` is not pre-installed here.
