# Project-specific R8 rules. CameraX, Compose, Coil and ML Kit ship their own consumer rules.

# ZXing looks up its readers directly; keep the decoder and encoder classes intact.
-keep class com.google.zxing.** { *; }
-dontwarn com.google.zxing.**

# The Rust engine finds these by name.
-keep class com.beyond.camera.engine.RustEngine { native <methods>; }
