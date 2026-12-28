# P05 compatibility gate intentionally starts with no application-specific keep rules.
-keep class org.vosk.LibVosk { *; }
-keep class * extends com.sun.jna.PointerType { *; }
-keep class com.sun.jna.** { *; }

# JNA 5.18.1 ships desktop window helpers in Native and Native$AWT even in
# the Android AAR. Vosk uses direct registration and PointerType, never AWT.
-dontwarn java.awt.Component
-dontwarn java.awt.GraphicsEnvironment
-dontwarn java.awt.HeadlessException
-dontwarn java.awt.Window
