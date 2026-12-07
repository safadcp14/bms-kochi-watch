package com.safad.bmsprobe

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * District (district.in) cinema pages are server-rendered Next.js: the whole
 * showtime list sits in the `__NEXT_DATA__` JSON blob, with no Cloudflare
 * challenge in the way. So instead of driving a WebView like BookMyShow, a
 * plain HTTPS GET + JSON parse is enough — cheaper and much faster to poll.
 *
 * Shape (verified live 2026-12-07):
 *   props.pageProps.data.cinemaId / cinemaName
 *   props.pageProps.data.serverState["<cinemaId><yyyy-MM-dd>"]        (key may be bare "<cinemaId>" with no date)
 *     .data.sessionDates            -> ["2026-12-07", …]   (District's date strip)
 *     .meta.cinema.name
 *     .meta.movies[]                -> { id (mid), frmtId, label, lang, scrnFmt, contentId }
 *     .pageData.sessions[]          -> { sid, mid, showDate, showTimeText, audi, premiumLabel, scrnFmt, lang, … }
 *
 * Returns the same [LoadResult] the BMS WebView path produces, with codes
 * converted back to yyyyMMdd so WatchService/UI logic stays source-agnostic.
 * If District starts blocking bare HTTP later, this is the one place to swap
 * in a WebView read of `document.getElementById('__NEXT_DATA__')`.
 */
/** One entry of `meta.movies`, keyed by its session `mid` when joining showtimes to titles. */
private data class DistrictMovieMeta(
    val label: String,
    val lang: String,
    val fmt: String,
    val contentId: String,
)

object DistrictPoller {

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    private val NEXT_DATA_RE =
        Regex("""<script[^>]*\bid="__NEXT_DATA__"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
    private val TITLE_RE = Regex("""<title[^>]*>(.*?)</title>""", RegexOption.DOT_MATCHES_ALL)

    suspend fun load(venue: Venue, targetDate: String, movies: List<Movie>): LoadResult {
        val url = venue.urlFor(targetDate)
        val targetDashed = dashed(targetDate)
        return withContext(Dispatchers.IO) { fetchAndParse(venue, targetDate, targetDashed, movies, url) }
    }

    private fun fetchAndParse(
        venue: Venue,
        targetDate: String,
        targetDashed: String,
        movies: List<Movie>,
        url: String,
    ): LoadResult {
        val started = System.currentTimeMillis()
        val conn = try {
            (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 20_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "text/html,application/xhtml+xml")
                setRequestProperty("Accept-Language", "en-IN,en;q=0.9")
            }
        } catch (e: Exception) {
            return LoadResult(
                error = "connect: ${e.message ?: e.javaClass.simpleName}",
                elapsedMs = System.currentTimeMillis() - started,
                href = url,
            )
        }

        try {
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText().take(3_000_000) } ?: ""
            val elapsed = System.currentTimeMillis() - started
            if (status !in 200..299) {
                val challenge = isChallenge(body, status)
                return LoadResult(
                    ok = false,
                    challenge = challenge,
                    elapsedMs = elapsed,
                    error = if (challenge) "challenge" else "HTTP $status",
                    href = url,
                    body = body.take(220),
                )
            }
            return parse(body, venue, targetDate, targetDashed, movies, url, elapsed)
        } catch (e: Exception) {
            return LoadResult(
                error = e.message ?: e.javaClass.simpleName,
                elapsedMs = System.currentTimeMillis() - started,
                href = url,
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun parse(
        html: String,
        venue: Venue,
        targetDate: String,
        targetDashed: String,
        movies: List<Movie>,
        url: String,
        elapsedMs: Long,
    ): LoadResult {
        val jsonText = NEXT_DATA_RE.find(html)?.groupValues?.get(1)
        if (jsonText == null) {
            val challenge = isChallenge(html, 200)
            return LoadResult(
                ok = false,
                challenge = challenge,
                elapsedMs = elapsedMs,
                error = if (challenge) "challenge" else "no NEXT_DATA",
                href = url,
                title = titleOf(html),
                body = bodyText(html),
            )
        }

        val root = runCatching { JSONObject(jsonText) }.getOrNull()
            ?: return LoadResult(error = "bad NEXT_DATA json", elapsedMs = elapsedMs, href = url)

        val data = root.optJSONObject("props")
            ?.optJSONObject("pageProps")
            ?.optJSONObject("data")
            ?: return LoadResult(error = "no pageProps.data", elapsedMs = elapsedMs, href = url)

        val serverState = data.optJSONObject("serverState")
            ?: return LoadResult(error = "no serverState", elapsedMs = elapsedMs, href = url)

        // Preferred key is "<cinemaId><yyyy-MM-dd>"; without ?fromdate the key is just "<cinemaId>".
        val numericId = venue.code.removePrefix("CD")
        val entry = serverState.optJSONObject("$numericId$targetDashed")
            ?: serverState.optJSONObject(numericId)
            ?: firstObjectValue(serverState)
            ?: return LoadResult(error = "no cinema entry", elapsedMs = elapsedMs, href = url)

        val sessionDates = entry.optJSONObject("data")
            ?.optJSONArray("sessionDates")
            .toStringList()
        // Back to yyyyMMdd so dateOpen / UI digit-strip logic is identical to BMS.
        val codes = sessionDates.map { it.replace("-", "") }

        val meta = entry.optJSONObject("meta")
        val cinemaName = meta?.optJSONObject("cinema")?.optString("name")
            ?.ifBlank { null }
            ?: data.optString("cinemaName").ifBlank { venue.name }

        // mid -> movie label/lang/format/contentId, for joining sessions to titles.
        val byMid = HashMap<String, DistrictMovieMeta>()
        val moviesArr = meta?.optJSONArray("movies")
        if (moviesArr != null) {
            for (i in 0 until moviesArr.length()) {
                val m = moviesArr.optJSONObject(i) ?: continue
                val mid = m.optString("id")
                if (mid.isBlank()) continue
                byMid[mid] = DistrictMovieMeta(
                    label = m.optString("label").ifBlank { m.optString("name") }.ifBlank { mid },
                    lang = m.optString("lang"),
                    fmt = m.optString("scrnFmt"),
                    contentId = m.opt("contentId")?.toString().orEmpty(),
                )
            }
        }

        val sessionsArr = entry.optJSONObject("pageData")?.optJSONArray("sessions")
        val shows = mutableListOf<Show>()
        val eventCounts = LinkedHashMap<String, Int>()
        val eventTitles = HashMap<String, String>()
        if (sessionsArr != null) {
            for (i in 0 until sessionsArr.length()) {
                val s = sessionsArr.optJSONObject(i) ?: continue
                if (s.optString("showDate") != targetDashed) continue
                val mid = s.optString("mid")
                val movieMeta = byMid[mid]
                val group = "MV${movieMeta?.contentId.orEmpty()}"
                eventCounts[group] = (eventCounts[group] ?: 0) + 1
                if (movieMeta != null) eventTitles[group] = movieMeta.label

                // Mirror the BMS JS pre-filter: only return watched movies (all of them when none configured).
                if (movies.isNotEmpty() && !matchesAny(movies, group, mid, movieMeta?.label.orEmpty())) continue

                val screen = listOf(
                    s.optString("audi"),
                    s.optString("premiumLabel"),
                    s.optString("scrnFmt").ifBlank { movieMeta?.fmt.orEmpty() },
                ).filter { it.isNotBlank() }.distinct().joinToString(" ")
                shows.add(
                    Show(
                        group = group,
                        code = mid,
                        title = movieMeta?.label.orEmpty(),
                        language = s.optString("lang").ifBlank { movieMeta?.lang.orEmpty() },
                        time = s.optString("showTimeText"),
                        status = s.optString("statusColor").ifBlank { s.opt("avail")?.toString().orEmpty() },
                        session = s.optString("sid"),
                        screen = screen,
                    )
                )
            }
        }

        return LoadResult(
            ok = true,
            codes = codes,
            all = codes,
            title = titleOf(html),
            body = bodyText(html),
            elapsedMs = elapsedMs,
            href = url,
            venueName = cinemaName,
            venueCode = venue.code,
            shows = shows,
            events = eventCounts.map { (g, c) -> EventSummary(g, eventTitles[g].orEmpty(), c) },
        )
    }

    /** Watched-movie test across sources: District group (MV…), session mid, or plain title. */
    private fun matchesAny(movies: List<Movie>, group: String, mid: String, label: String): Boolean {
        if (label.isBlank() && group == "MV") return false
        val labelKey = label.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }
        return movies.any { m ->
            (m.group.isNotBlank() && m.group == group) ||
                m.code == group ||
                m.code == mid ||
                (labelKey.isNotBlank() && m.titleKey() == labelKey)
        }
    }

    private fun dashed(yyyymmdd: String): String =
        if (yyyymmdd.length == 8 && yyyymmdd.all { it.isDigit() }) {
            "${yyyymmdd.substring(0, 4)}-${yyyymmdd.substring(4, 6)}-${yyyymmdd.substring(6, 8)}"
        } else yyyymmdd

    private fun firstObjectValue(obj: JSONObject): JSONObject? {
        val keys = obj.keys()
        while (keys.hasNext()) {
            obj.optJSONObject(keys.next())?.let { return it }
        }
        return null
    }

    private fun isChallenge(body: String, status: Int): Boolean {
        val b = body.lowercase()
        return status == 403 || status == 503 ||
            "just a moment" in b || "attention required" in b ||
            "verifying you are human" in b || "access denied" in b ||
            "captcha" in b || "have been blocked" in b
    }

    private fun titleOf(html: String): String =
        TITLE_RE.find(html)?.groupValues?.get(1)?.trim()
            ?.replace("&amp;", "&")?.replace("&#39;", "'")?.replace("&quot;", "\"")
            .orEmpty()

    private fun bodyText(html: String): String =
        html.replace(Regex("<script.*?</script>", RegexOption.DOT_MATCHES_ALL), " ")
            .replace(Regex("<[^>]+>"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(220)

    private fun org.json.JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return buildList { for (i in 0 until length()) add(optString(i)) }
    }
}
