# JNI: native code calls these classes and methods by name.
-keep class dev.cinemaengine.engine.nativebridge.** { *; }
-keep class dev.cinemaengine.engine.source.MediaSource { *; }
-keep class * implements dev.cinemaengine.engine.source.MediaSource { *; }
