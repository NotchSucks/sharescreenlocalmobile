# WebRTC calls into Java from native code (JNI): keep its classes and members as they are.
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**
