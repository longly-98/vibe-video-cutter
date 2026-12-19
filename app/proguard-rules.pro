# JNI: giữ nguyên tên lớp và hàm mà mã C gọi tới.
-keep class com.vibe.videocutter.core.NativeCutter { *; }
-keep interface com.vibe.videocutter.core.ProgressListener { *; }
-keep class * implements com.vibe.videocutter.core.ProgressListener { *; }
