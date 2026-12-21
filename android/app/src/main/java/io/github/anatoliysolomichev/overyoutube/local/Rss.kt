package io.github.anatoliysolomichev.overyoutube.local

import java.io.IOException
import java.io.InputStream
import java.time.OffsetDateTime
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import okhttp3.OkHttpClient
import okhttp3.Request
import org.w3c.dom.Element

/**
 * RSS каналов YouTube — как на сервере (ytarchive/rss.py): у каждого канала
 * Atom-лента с 15 последними роликами. Без ключей; Shorts отличаются только
 * ссылкой /shorts/<id>.
 */
object Rss {
    private const val FEED_URL = "https://www.youtube.com/feeds/videos.xml?channel_id="
    private const val ATOM = "http://www.w3.org/2005/Atom"
    private const val YT = "http://www.youtube.com/xml/schemas/2015"

    data class Entry(
        val videoId: String,
        val channelId: String,
        val channelTitle: String,
        val title: String,
        /** Секунды от эпохи. */
        val publishedAt: Double,
        val isShort: Boolean,
    )

    data class ChannelFeed(val title: String, val entries: List<Entry>)

    class FeedError(message: String) : IOException(message)

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    /** Лента канала. Ходит в сеть — звать не из главного потока. */
    fun fetch(channelId: String): ChannelFeed {
        val request = Request.Builder().url(FEED_URL + channelId).build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw FeedError("HTTP ${resp.code}")
            val body = resp.body ?: throw FeedError("пустой ответ")
            return try {
                parse(body.byteStream())
            } catch (e: Exception) {
                if (e is IOException) throw e
                throw FeedError("не разобрать XML: ${e.message}")
            }
        }
    }

    fun parse(xml: InputStream): ChannelFeed {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = factory.newDocumentBuilder().parse(xml)
        val root = doc.documentElement
        val channelTitle = root.child(ATOM, "title")?.textContent.orEmpty()
        val entries = mutableListOf<Entry>()
        val nodes = root.getElementsByTagNameNS(ATOM, "entry")
        for (i in 0 until nodes.length) {
            val entry = nodes.item(i) as? Element ?: continue
            val videoId = entry.child(YT, "videoId")?.textContent?.trim().orEmpty()
            if (videoId.isEmpty()) continue
            val links = entry.getElementsByTagNameNS(ATOM, "link")
            var href = ""
            for (j in 0 until links.length) {
                val link = links.item(j) as? Element ?: continue
                if (link.getAttribute("rel") == "alternate") href = link.getAttribute("href")
            }
            val author = (entry.child(ATOM, "author"))?.child(ATOM, "name")?.textContent.orEmpty()
            entries += Entry(
                videoId = videoId,
                channelId = entry.child(YT, "channelId")?.textContent?.trim().orEmpty(),
                channelTitle = author.ifEmpty { channelTitle },
                title = entry.child(ATOM, "title")?.textContent.orEmpty(),
                publishedAt = timestamp(entry.child(ATOM, "published")?.textContent),
                isShort = "/shorts/" in href,
            )
        }
        return ChannelFeed(channelTitle, entries)
    }

    private fun Element.child(ns: String, name: String): Element? {
        var node = firstChild
        while (node != null) {
            if (node is Element && node.namespaceURI == ns && node.localName == name) return node
            node = node.nextSibling
        }
        return null
    }

    private fun timestamp(text: String?): Double = text?.trim()?.let {
        runCatching { OffsetDateTime.parse(it).toEpochSecond().toDouble() }.getOrNull()
    } ?: 0.0
}
