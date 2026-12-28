# --- UniFFI 0.28 & JNA Keep Rules ---
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { *; }
-keep interface com.sun.jna.** { *; }
-keepclassmembers class * implements com.sun.jna.Callback { *; }
-keepclassmembers class * implements com.sun.jna.Library { *; }
-keep class uniffi.velotrans_core.** { *; }
-keepclassmembers class uniffi.velotrans_core.** { *; }
-keep class uniffi.** { *; }
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
-dontwarn java.awt.**
-dontwarn javax.swing.**
-dontwarn com.sun.jna.**

# --- ML Kit Play Services OCR (4 scripts) ---
-keep class com.google.mlkit.vision.** { *; }
-keep class com.google.mlkit.common.** { *; }
-keep class com.google.android.gms.vision.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_text_common.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_text_bundled_common.** { *; }
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.**

# --- VeloTrans core & services ---
-keep class com.velotrans.app.core.** { *; }
-keepclassmembers class com.velotrans.app.service.** { *; }

-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
