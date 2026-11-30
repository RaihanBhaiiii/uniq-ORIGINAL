package com.uniqbrowser

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

data class OfflineArticle(
    val url: String,
    val title: String,
    val text: String,
    val site: String,
    val minutes: Int,
    val time: Long
)

/**
 * Reader mode: the page script pulls the main article out of the document, and the app
 * draws it in its own reading surface with a theme and text-size control. Saved articles
 * are kept on the device so they open without a connection.
 */
object ReaderMode {
    const val KEY_OFFLINE = "offline_articles"
    const val KEY_THEME = "reader_theme"
    const val KEY_SIZE = "reader_text_size"
    const val THEME_LIGHT = 0
    const val THEME_SEPIA = 1
    const val THEME_DARK = 2

    // Finds the densest article container, strips navigation and chrome, then reports the
    // reading text plus a rough reading time through the UniqReader bridge.
    val EXTRACT_SCRIPT = """
        (function(){
          try {
            var pick = document.querySelector('article') ||
              document.querySelector('main') ||
              document.querySelector('[role=main]');
            if (!pick) {
              var best = null, bestScore = 0;
              var nodes = document.querySelectorAll('div,section,td');
              var limit = Math.min(nodes.length, 600);
              for (var i = 0; i < limit; i++) {
                var node = nodes[i];
                var paragraphs = node.querySelectorAll('p');
                var score = 0;
                for (var j = 0; j < paragraphs.length; j++) {
                  score += (paragraphs[j].innerText || '').length;
                }
                if (score > bestScore && score > 400) { bestScore = score; best = node; }
              }
              pick = best || document.body;
            }
            if (!pick) return;
            var clone = pick.cloneNode(true);
            var strip = clone.querySelectorAll('script,style,noscript,form,iframe,svg,button,input,select,nav,footer,aside,[aria-hidden=true]');
            for (var k = 0; k < strip.length; k++) {
              if (strip[k].parentNode) strip[k].parentNode.removeChild(strip[k]);
            }
            var blocks = [];
            var items = clone.querySelectorAll('h1,h2,h3,h4,p,li,blockquote,pre,figcaption');
            for (var m = 0; m < items.length; m++) {
              var text = (items[m].innerText || '').replace(/\s+/g, ' ').trim();
              if (text.length < 2) continue;
              blocks.push(text);
              if (blocks.length >= 800) break;
            }
            var body = blocks.length ? blocks.join('\n\n') :
              (clone.innerText || '').replace(/\n{3,}/g, '\n\n').trim();
            if (body.length > 400000) body = body.slice(0, 400000);
            var title = '';
            var meta = document.querySelector('meta[property="og:title"]');
            if (meta && meta.content) title = meta.content;
            if (!title) title = document.title || location.hostname;
            var byline = '';
            var author = document.querySelector('meta[name=author]');
            if (author && author.content) byline = author.content;
            var words = body.split(/\s+/).length;
            var minutes = Math.max(1, Math.round(words / 220));
            var payload = JSON.stringify({
              title: title,
              byline: byline,
              text: body,
              minutes: minutes,
              url: location.href,
              site: location.hostname
            });
            if (window.UniqReader && window.UniqReader.show) window.UniqReader.show(payload);
          } catch (e) {}
        })();
    """.trimIndent()

    fun parse(payload: String?): OfflineArticle? {
        val raw = payload?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return try {
            val json = JSONObject(raw)
            val text = json.optString("text")
            if (text.isBlank()) return null
            OfflineArticle(
                url = json.optString("url"),
                title = json.optString("title").ifBlank { json.optString("site", "Article") },
                text = text,
                site = json.optString("site"),
                minutes = json.optInt("minutes", 1).coerceAtLeast(1),
                time = System.currentTimeMillis()
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun load(prefs: SharedPreferences): List<OfflineArticle> {
        val raw = prefs.getString(KEY_OFFLINE, null) ?: return emptyList()
        val result = mutableListOf<OfflineArticle>()
        try {
            val array = JSONArray(raw)
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val text = item.optString("text")
                if (text.isBlank()) continue
                result.add(
                    OfflineArticle(
                        url = item.optString("url"),
                        title = item.optString("title", "Article"),
                        text = text,
                        site = item.optString("site"),
                        minutes = item.optInt("minutes", 1).coerceAtLeast(1),
                        time = item.optLong("time", 0L)
                    )
                )
            }
        } catch (_: Throwable) {
            result.clear()
        }
        return result
    }

    fun save(prefs: SharedPreferences, article: OfflineArticle) {
        val entries = load(prefs).filterNot { it.url == article.url }.toMutableList()
        entries.add(0, article)
        write(prefs, entries)
    }

    fun remove(prefs: SharedPreferences, url: String) {
        write(prefs, load(prefs).filterNot { it.url == url })
    }

    fun isSaved(prefs: SharedPreferences, url: String): Boolean =
        url.isNotBlank() && load(prefs).any { it.url == url }

    private fun write(prefs: SharedPreferences, entries: List<OfflineArticle>) {
        val array = JSONArray()
        entries.take(50).forEach { entry ->
            array.put(JSONObject().apply {
                put("url", entry.url)
                put("title", entry.title)
                put("text", entry.text)
                put("site", entry.site)
                put("minutes", entry.minutes)
                put("time", entry.time)
            })
        }
        prefs.edit().putString(KEY_OFFLINE, array.toString()).apply()
    }
}
