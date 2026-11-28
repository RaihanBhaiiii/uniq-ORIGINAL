package com.uniqbrowser

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.Executors

/** One story in the home feed. */
data class FeedStory(
    val title: String,
    val url: String,
    val source: String,
    val sourceUrl: String,
    val image: String?,
    val age: String
)

/**
 * Headlines for the home screen, read from the public Google News RSS feed with a tiny
 * in-memory cache so switching tabs does not re-download the list.
 */
object HomeFeed {
    private const val FEED_URL = "https://news.google.com/rss?hl=en-US&gl=US&ceid=US:en"
    private const val MAX_STORIES = 8
    private const val CACHE_MILLIS = 10 * 60 * 1000L
    private const val TRENDS_URL = "https://trends.google.com/trending/rss?geo=US"
    private const val MAX_TRENDS = 6
    private const val TRENDS_CACHE_MILLIS = 30 * 60 * 1000L
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/122.0 Mobile Safari/537.36"

    private val pool = Executors.newFixedThreadPool(3)
    private val imageCache = LruCache<String, Bitmap>(32)

    @Volatile
    private var cached: List<FeedStory> = emptyList()

    @Volatile
    private var cachedAt = 0L

    @Volatile
    private var cachedTrends: List<String> = emptyList()

    @Volatile
    private var trendsAt = 0L

    fun cachedStories(): List<FeedStory> = cached

    fun cachedTrends(): List<String> = cachedTrends

    /**
     * What people are searching right now, from the public Google Trends feed. Chrome shows
     * the same list in the empty omnibox, so the search suggestions open with something
     * useful before anything has been typed.
     */
    fun loadTrends(callback: (List<String>) -> Unit) {
        val now = System.currentTimeMillis()
        if (cachedTrends.isNotEmpty() && now - trendsAt < TRENDS_CACHE_MILLIS) {
            callback(cachedTrends)
            return
        }
        pool.execute {
            val trends = try {
                fetchTrends()
            } catch (_: Throwable) {
                emptyList()
            }
            if (trends.isNotEmpty()) {
                cachedTrends = trends
                trendsAt = System.currentTimeMillis()
            }
            callback(if (trends.isEmpty()) cachedTrends else trends)
        }
    }

    private fun fetchTrends(): List<String> {
        val connection = (URL(TRENDS_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 8000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
        }
        val xml = try {
            connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            connection.disconnect()
        }
        val trends = mutableListOf<String>()
        val itemPattern = Regex("<item>(.*?)</item>", setOf(RegexOption.DOT_MATCHES_ALL))
        for (match in itemPattern.findAll(xml)) {
            val title = tag(match.groupValues[1], "title")?.trim().orEmpty()
            if (title.isBlank()) continue
            if (trends.any { it.equals(title, ignoreCase = true) }) continue
            trends.add(title)
            if (trends.size >= MAX_TRENDS) break
        }
        return trends
    }

    fun load(force: Boolean = false, callback: (List<FeedStory>) -> Unit) {
        val now = System.currentTimeMillis()
        if (!force && cached.isNotEmpty() && now - cachedAt < CACHE_MILLIS) {
            callback(cached)
            return
        }
        pool.execute {
            val stories = try {
                fetch()
            } catch (_: Throwable) {
                emptyList()
            }
            if (stories.isNotEmpty()) {
                cached = stories
                cachedAt = System.currentTimeMillis()
            }
            callback(if (stories.isEmpty()) cached else stories)
        }
    }

    fun loadImage(url: String, callback: (Bitmap?) -> Unit) {
        if (url.isBlank()) {
            callback(null)
            return
        }
        imageCache.get(url)?.let {
            callback(it)
            return
        }
        pool.execute {
            val bitmap = try {
                val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 6000
                    readTimeout = 6000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", USER_AGENT)
                }
                val raw = try {
                    connection.inputStream.use { it.readBytes() }
                } finally {
                    connection.disconnect()
                }
                BitmapFactory.decodeByteArray(raw, 0, raw.size)
            } catch (_: Throwable) {
                null
            }
            if (bitmap != null) imageCache.put(url, bitmap)
            callback(bitmap)
        }
    }

    private fun fetch(): List<FeedStory> {
        val connection = (URL(FEED_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 8000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
        }
        val xml = try {
            connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            connection.disconnect()
        }
        val stories = mutableListOf<FeedStory>()
        val itemPattern = Regex("<item>(.*?)</item>", setOf(RegexOption.DOT_MATCHES_ALL))
        for (match in itemPattern.findAll(xml)) {
            val block = match.groupValues[1]
            val title = tag(block, "title")
            val link = tag(block, "link")
            if (title.isNullOrBlank() || link.isNullOrBlank() || !link.startsWith("http")) continue
            val sourceUrl = Regex("<source[^>]+url=\"([^\"]+)\"")
                .find(block)?.groupValues?.get(1)
                .orEmpty()
            val source = tag(block, "source")?.takeIf { it.isNotBlank() }
                ?: sourceUrl.substringAfter("://").substringBefore("/").removePrefix("www.")
            val image = Regex("<img[^>]+src=\"([^\"]+)\"")
                .find(block)?.groupValues?.get(1)
                ?: Regex("<media:content[^>]+url=\"([^\"]+)\"")
                    .find(block)?.groupValues?.get(1)
            stories.add(
                FeedStory(
                    title = title,
                    url = link,
                    source = source.ifBlank { "Google News" },
                    sourceUrl = sourceUrl,
                    image = image,
                    age = ageOf(tag(block, "pubDate").orEmpty())
                )
            )
            if (stories.size >= MAX_STORIES) break
        }
        return stories
    }

    private fun tag(block: String, name: String): String? {
        val pattern = Regex("<$name[^>]*>(.*?)</$name>", setOf(RegexOption.DOT_MATCHES_ALL))
        val raw = pattern.find(block)?.groupValues?.get(1) ?: return null
        return clean(raw)
    }

    private fun clean(value: String): String = value
        .replace("<![CDATA[", "")
        .replace("]]>", "")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .trim()

    private fun ageOf(published: String): String {
        if (published.isBlank()) return ""
        val parsed = try {
            SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.ENGLISH).parse(published)
        } catch (_: Throwable) {
            null
        } ?: return ""
        val minutes = ((System.currentTimeMillis() - parsed.time) / 60000L).coerceAtLeast(1L)
        return when {
            minutes < 60 -> "${minutes}m"
            minutes < 24 * 60 -> "${minutes / 60}h"
            else -> "${minutes / (24 * 60)}d"
        }
    }
}
