# JNI entry points are invoked by name from native-adblock/src/lib.rs.
-keep class com.uniqbrowser.NativeAdBlocker { *; }

# GeckoView's dependency graph includes SnakeYAML's Java SE bean-introspection path;
# Android has no java.beans package and this optional introspection API is not used here.
-dontwarn java.beans.**
