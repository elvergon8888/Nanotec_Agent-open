package com.nanotec.core.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLDecoder

/**
 * Búsqueda web real sin API key (HTML de DuckDuckGo). Sustituye al stub que devolvía siempre
 * {"results":[]}. Usa el OkHttpClient seguro recibido (DNS público fijado, sin redirects).
 */
object DuckDuckGoSearchBackend : WebSearchBackend {
    private val anchor = Regex(
        """<a[^>]*class="[^"]*result__a[^"]*"[^>]*href="([^"]+)"[^>]*>(.*?)</a>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )
    private val snippet = Regex(
        """class="[^"]*result__snippet[^"]*"[^>]*>(.*?)</a>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )

    override suspend fun search(query: String, maxResults: Int, httpClient: OkHttpClient): String =
        withContext(Dispatchers.IO) {
            val url = "https://html.duckduckgo.com/html/".toHttpUrl().newBuilder()
                .addQueryParameter("q", query).build()
            val request = Request.Builder().url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 10) NanotecAgent/0.2")
                .get().build()
            val html = httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IllegalStateException("Búsqueda HTTP ${response.code}")
                response.body?.source()?.readByteArray(1024L * 1024L)?.decodeToString().orEmpty()
            }
            val titles = anchor.findAll(html).toList()
            val snippets = snippet.findAll(html).map { clean(it.groupValues[1]) }.toList()
            buildJsonObject {
                put("query", query)
                put("results", buildJsonArray {
                    titles.take(maxResults).forEachIndexed { i, m ->
                        add(buildJsonObject {
                            put("title", clean(m.groupValues[2]))
                            put("url", realUrl(m.groupValues[1]))
                            put("snippet", snippets.getOrElse(i) { "" })
                        })
                    }
                })
            }.toString()
        }

    private fun realUrl(href: String): String {
        val decoded = href.replace("&amp;", "&")
        val target = Regex("""[?&]uddg=([^&]+)""").find(decoded)?.groupValues?.get(1)
        return when {
            target != null -> URLDecoder.decode(target, "UTF-8")
            decoded.startsWith("//") -> "https:$decoded"
            else -> decoded
        }
    }

    private fun clean(raw: String): String =
        raw.replace(Regex("<[^>]*>"), "")
            .replace("&amp;", "&").replace("&quot;", "\"").replace("&#x27;", "'")
            .replace("&lt;", "<").replace("&gt;", ">")
            .replace(Regex("\\s+"), " ").trim()
}
