# JNI entry points are invoked by name from native-adblock/src/lib.rs.
-keep class com.uniqbrowser.NativeAdBlocker { *; }
# R8: okio references javax.annotation.Nullable; jsr305 provides it.
# Silence any remaining warnings for that annotation package.
-dontwarn javax.annotation.**
