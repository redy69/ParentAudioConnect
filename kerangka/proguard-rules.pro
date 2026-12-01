# Kerangka-specific R8 rules.
# Android manifest components are kept by the Android Gradle Plugin.
# SDK-specific consumer rules are supplied by their respective dependencies.
# Keep runtime-visible metadata used by Kotlin, Firebase, and Android libraries.
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keep @androidx.annotation.Keep class * { *; }
-keepclassmembers class * {
    @androidx.annotation.Keep *;
}
