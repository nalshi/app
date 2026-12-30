# Keep Shizuku UserService & AIDL stubs intact under R8
-keep class com.voxshift.voicechanger.shizuku.AudioInjectorUserService { *; }
-keep class com.voxshift.voicechanger.shizuku.ShellContextWrapper { *; }
-keep class com.voxshift.voicechanger.IAudioInjectorService { *; }
-keep class com.voxshift.voicechanger.IAudioInjectorService$Stub { *; }
-keep class com.voxshift.voicechanger.IAudioInjectorService$Stub$Proxy { *; }

# Keep JNI native bridge methods
-keepclasseswithmembernames class com.voxshift.voicechanger.audio.NativeAudioBridge {
    native <methods>;
}

# Keep ONNX Runtime & HiddenApiBypass reflection targets
-keep class ai.onnxruntime.** { *; }
-keep class org.lsposed.hiddenapibypass.** { *; }
-keep class rikka.shizuku.** { *; }
