# TUC

Android chat app that runs GGUF models on the device with llama.cpp. It uses the inference library in `examples/llama.android/lib`.

## Build

Open this folder in Android Studio, or run:

```sh
cd examples/tuc.android
./gradlew assembleDebug
```

The APK is at `app/build/outputs/apk/debug/`. The `TUC Android APK` GitHub workflow also builds it and uploads it as the `TUC-apk` artifact.

## Use

1. Copy a small GGUF model to the phone (for example a Q4 model of 1B-3B parameters).
2. Open TUC and tap the folder button to pick the file.
3. When the model is loaded, type a message and tap send.

Needs Android 11 (API 30) or newer, arm64 or x86_64.
