# JNI entry points are invoked by name from native-adblock/src/lib.rs.
-keep class com.uniqbrowser.NativeAdBlocker { *; }

# Gecko resolves these classes from native code by name, so they must never be renamed
# or stripped if shrinking is turned back on.
-keep class org.mozilla.geckoview.** { *; }
-keepclassmembers class org.mozilla.geckoview.** { *; }
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod

# GeckoView's dependency graph includes SnakeYAML's Java SE bean-introspection path;
# Android has no java.beans package and this optional introspection API is not used here.
-dontwarn java.beans.**
