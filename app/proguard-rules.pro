# TDLib JNI classes: TDLib calls these by name from native code.
-keep class org.drinkless.tdlib.** { *; }
-keepclassmembers class org.drinkless.tdlib.** { *; }
-dontwarn org.drinkless.tdlib.**
# JNI entry points are invoked by name from native-adblock/src/lib.rs.
-keep class com.uniqbrowser.NativeAdBlocker { *; }
# JNI entry points are invoked by name from rust-core/src/lib.rs.
-keep class com.uniqbrowser.core.RustCore { *; }
# R8: okio references javax.annotation.Nullable; jsr305 provides it.
# Silence any remaining warnings for that annotation package.
-dontwarn javax.annotation.**
