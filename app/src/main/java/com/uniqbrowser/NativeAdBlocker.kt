package com.uniqbrowser

internal object NativeAdBlocker {
    init {
        System.loadLibrary("uniqadblock")
    }

    external fun nativeInit(filters: String, resourcesJson: String): Boolean
    external fun nativeIsReady(): Boolean
    external fun nativeShouldBlock(url: String, sourceUrl: String, requestType: String, method: String): Boolean
    external fun nativeCosmeticCss(url: String): String
    external fun nativeScriptlets(url: String): String
}
