-keep class com.jhaiian.clint.** { *; }
-keepattributes SourceFile,LineNumberTable
-keep class android.webkit.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-keep class okhttp3.** { *; }
-keep class okio.** { *; }
-keep public class com.caverock.androidsvg.** { *; }
-keep class com.google.flatbuffers.** { *; }
-dontwarn com.google.flatbuffers.**
-dontwarn pl.droidsonroids.gif.**

# youtubedl-android & ffmpeg
-keep class com.yausername.youtubedl_android.** { *; }
-keep class com.yausername.ffmpeg.** { *; }
-keep class com.yausername.youtubedl_common.** { *; }
-keep class com.fasterxml.jackson.annotation.** { *; }
-keep class com.fasterxml.jackson.databind.** { *; }
-keepclassmembers class * {
    @com.fasterxml.jackson.annotation.* <fields>;
    @com.fasterxml.jackson.annotation.* <methods>;
}
-dontwarn com.fasterxml.jackson.**
-dontwarn org.apache.commons.compress.**

# libtorrent4j
-keep class org.libtorrent4j.** { *; }
-dontwarn org.libtorrent4j.**
