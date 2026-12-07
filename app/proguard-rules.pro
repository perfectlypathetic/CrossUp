# CrossUp R8 / ProGuard kuralları

# Hata ayıklama için satır numaralarını koru
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Android bileşenleri (Manifest'te tanımlı)
-keep public class com.example.crossup.CrossUpApp
-keep public class com.example.crossup.MainActivity
-keep public class com.example.crossup.ReviewActivity
-keep public class com.example.crossup.service.CaptureService
-keep public class com.example.crossup.UpdateService
-keep public class com.example.crossup.InstallReceiver
-keep public class com.example.crossup.AppUpdatedReceiver

# ML Kit Text Recognition
-keep class com.google.mlkit.** { *; }
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.**

# Kotlin Coroutines
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-dontwarn kotlinx.coroutines.**

# TensorFlow Lite (MobileCLIP / ikon gömücü)
-keep class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.**
