# P05 compatibility gate intentionally starts with no application-specific keep rules.
-keep class org.vosk.LibVosk { *; }
-keep class * extends com.sun.jna.PointerType { *; }
-keep class com.sun.jna.** { *; }
