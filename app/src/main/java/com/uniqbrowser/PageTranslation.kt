package com.uniqbrowser

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class TranslationLanguage(val code: String, val label: String)

/**
 * Page translation. The visible text of the page is collected by a small script, sent to
 * Google Translate's public endpoint, and written back into the same text nodes. The
 * caller always shows the external-service notice before anything leaves the device.
 */
object PageTranslation {
    const val ENDPOINT = "https://translate.googleapis.com/translate_a/single"

    val languages = listOf(
        TranslationLanguage("en", "English"),
        TranslationLanguage("hi", "Hindi"),
        TranslationLanguage("bn", "Bengali"),
        TranslationLanguage("ur", "Urdu"),
        TranslationLanguage("ar", "Arabic"),
        TranslationLanguage("es", "Spanish"),
        TranslationLanguage("fr", "French"),
        TranslationLanguage("de", "German"),
        TranslationLanguage("pt", "Portuguese"),
        TranslationLanguage("ru", "Russian"),
        TranslationLanguage("zh-CN", "Chinese (Simplified)"),
        TranslationLanguage("ja", "Japanese"),
        TranslationLanguage("ko", "Korean"),
        TranslationLanguage("id", "Indonesian"),
        TranslationLanguage("tr", "Turkish"),
        TranslationLanguage("vi", "Vietnamese")
    )

    fun label(code: String): String =
        languages.firstOrNull { it.code.equals(code, ignoreCase = true) }?.label ?: code

    // The collection and the replacement walk the document with the same TreeWalker filter
    // so node order always matches the translated strings.
    private const val WALKER_FILTER = """
        var walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT, {
          acceptNode: function(node) {
            if (!node.nodeValue || !node.nodeValue.trim()) return NodeFilter.FILTER_REJECT;
            var parent = node.parentNode;
            if (!parent) return NodeFilter.FILTER_REJECT;
            var tag = (parent.nodeName || '').toLowerCase();
            if (tag === 'script' || tag === 'style' || tag === 'noscript' ||
                tag === 'textarea' || tag === 'code' || tag === 'pre') {
              return NodeFilter.FILTER_REJECT;
            }
            return NodeFilter.FILTER_ACCEPT;
          }
        });
    """

    val COLLECT_SCRIPT = """
        (function(){
          try {
            $WALKER_FILTER
            var items = [];
            var node;
            while ((node = walker.nextNode())) {
              items.push(node.nodeValue);
              if (items.length >= 160) break;
            }
            if (window.UniqTranslate && window.UniqTranslate.collect) {
              window.UniqTranslate.collect(JSON.stringify(items));
            }
          } catch (e) {}
        })();
    """.trimIndent()

    fun replaceScript(translations: List<String>): String {
        val array = JSONArray()
        translations.forEach { array.put(it) }
        return """
            (function(){
              try {
                var texts = ${array};
                $WALKER_FILTER
                var index = 0, applied = 0, node;
                while ((node = walker.nextNode())) {
                  if (index >= texts.length) break;
                  var value = texts[index];
                  if (typeof value === 'string' && value.trim()) node.nodeValue = value;
                  index++;
                  applied++;
                }
                return applied;
              } catch (e) { return 0; }
            })();
        """.trimIndent()
    }

    /** Translates each string, keeping the list length stable. Originals are kept on failure. */
    fun translate(texts: List<String>, target: String): List<String> {
        if (texts.isEmpty()) return texts
        val result = ArrayList<String>(texts.size)
        var index = 0
        while (index < texts.size) {
            val batch = mutableListOf<String>()
            var size = 0
            while (index < texts.size && batch.size < 24 && size < 1400) {
                val value = texts[index]
                batch.add(value)
                size += value.length + 1
                index++
            }
            val translated = request(batch.joinToString("\n"), target)
            val parts = translated?.split("\n", limit = batch.size) ?: emptyList()
            if (translated != null && parts.size == batch.size) {
                result.addAll(parts)
            } else {
                result.addAll(batch)
            }
        }
        return result
    }

    private fun request(text: String, target: String): String? {
        if (text.isBlank()) return text
        val url = "$ENDPOINT?client=gtx&sl=auto&tl=${Uri.encode(target)}&dt=t&q=${Uri.encode(text)}"
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 15000
                setRequestProperty("Accept", "application/json")
            }
            if (connection!!.responseCode !in 200..299) return null
            val body = connection!!.inputStream.bufferedReader().use { it.readText() }
            val parsed = JSONArray(body)
            val segments = parsed.optJSONArray(0) ?: return null
            val builder = StringBuilder()
            for (index in 0 until segments.length()) {
                val segment = segments.optJSONArray(index) ?: continue
                val piece = segment.optString(0)
                if (piece.isNotEmpty()) builder.append(piece)
            }
            builder.toString().ifBlank { null }
        } catch (_: Throwable) {
            null
        } finally {
            try {
                connection?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }
}
