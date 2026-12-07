package com.safad.bmsprobe

/**
 * Parses the URLs a person can actually copy, from both sources:
 *
 *   https://in.bookmyshow.com/cinemas/kochi/padma-cinema-kochi/buytickets/PMCE/20261217
 *   https://in.bookmyshow.com/movies/kochi/avengers-doomsday/ET00526329
 *   https://www.district.in/movies/leena-theatre-…-kottakkal-CD27908?fromdate=2026-12-07
 *   https://www.district.in/movies/sangeeth-…-kottakkal-CD24246?utm_source=paytm_redirection
 *   https://www.district.in/movies/avengers-doomsday-movie-tickets-MV176735
 *
 * The BMS cinema URL must include /buytickets/<CODE>; that code and the slug are all
 * the app needs to rebuild the page for any date. District's slug already ends in
 * -CD<id>, which is all that is needed there too.
 */
object BmsLinks {

    private val venueRe = Regex(
        """bookmyshow\.com/cinemas/([a-z0-9-]+)/([a-z0-9-]+)/buytickets/([a-z0-9]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val movieRe = Regex(
        """bookmyshow\.com/movies/([a-z0-9-]+)/([a-z0-9-]+)/(ET\d{6,})""",
        RegexOption.IGNORE_CASE,
    )
    // District cinema: last segment ends in -CD<digits> (query params are ignored).
    private val districtVenueRe = Regex(
        """district\.in/movies/([a-z0-9][a-z0-9-]*?-CD\d+)""",
        RegexOption.IGNORE_CASE,
    )
    // District movie: last segment ends in -MV<digits>, e.g. …-movie-tickets-MV176735
    private val districtMovieRe = Regex(
        """district\.in/movies/([a-z0-9][a-z0-9-]*?-MV\d+)""",
        RegexOption.IGNORE_CASE,
    )
    private val eventCodeRe = Regex("""\b(ET\d{6,})\b""", RegexOption.IGNORE_CASE)
    private val districtMovieCodeRe = Regex("""\b(MV\d{4,})\b""", RegexOption.IGNORE_CASE)
    private val venueCodeRe = Regex("""^[A-Z0-9]{3,10}$""")

    fun parseVenue(input: String, fallbackRegion: String = "kochi"): Venue? {
        val raw = input.trim()
        if (raw.isEmpty()) return null

        venueRe.find(raw)?.let { m ->
            val region = m.groupValues[1].lowercase()
            val slug = m.groupValues[2].lowercase()
            val code = m.groupValues[3].uppercase()
            if (validPart(region) && validPart(slug) && validCode(code)) {
                return Venue(code, prettySlug(slug), region, slug)
            }
        }

        districtVenueRe.find(raw)?.let { m ->
            val segment = m.groupValues[1].lowercase()
            val code = segment.substringAfterLast("-cd").let { "CD$it" }.uppercase()
            if (validCode(code)) {
                val nameSlug = segment.replace(Regex("""-cd\d+$"""), "")
                // District's route is case-sensitive about the suffix: -cd27908 404s, -CD27908 works.
                val storedSlug = "$nameSlug-$code"
                return Venue(code, prettySlug(nameSlug), "district", storedSlug, VenueSource.DISTRICT)
            }
        }

        // A bare cinema code is only useful if it is one of the built-ins; for
        // anything else we need the /cinemas/<region>/<slug>/buytickets/<CODE> URL.
        val code = raw.uppercase()
        if (venueCodeRe.matches(code)) {
            SEED_VENUES.firstOrNull { it.code == code }?.let { return it }
        }
        return null
    }

    fun parseMovie(input: String, fallbackRegion: String = "kochi"): Movie? {
        val raw = input.trim()
        if (raw.isEmpty()) return null

        movieRe.find(raw)?.let { m ->
            val region = m.groupValues[1].lowercase()
            val slug = m.groupValues[2].lowercase()
            val code = m.groupValues[3].uppercase()
            if (validPart(region) && validPart(slug)) {
                return Movie(code = code, title = prettySlug(slug), slug = slug, region = region)
            }
        }

        districtMovieRe.find(raw)?.let { m ->
            val segment = m.groupValues[1].lowercase()
            val code = segment.substringAfterLast("-").uppercase()
            if (validCode(code)) {
                val baseSlug = segment.replace(Regex("""-mv\d+$"""), "")
                val titleSlug = baseSlug
                    .replace(Regex("""-movie-tickets-in-[a-z0-9-]+$"""), "")
                    .replace(Regex("""-movie-tickets$"""), "")
                return Movie(
                    code = code,
                    group = code,
                    title = prettySlug(titleSlug),
                    slug = "$baseSlug-$code",
                    region = "district",
                    source = VenueSource.DISTRICT,
                )
            }
        }

        val code = eventCodeRe.find(raw)?.groupValues?.get(1)?.uppercase()
        if (code != null) {
            return Movie(code = code, title = code, region = fallbackRegion)
        }
        val mvCode = districtMovieCodeRe.find(raw)?.groupValues?.get(1)?.uppercase()
            ?: return null
        return Movie(
            code = mvCode, group = mvCode, title = mvCode,
            region = "district", source = VenueSource.DISTRICT,
        )
    }

    private fun validPart(s: String) = s.isNotEmpty() && s.all { it.isLetterOrDigit() || it == '-' }
    private fun validCode(s: String) = s.length in 3..12 && s.all { it.isLetterOrDigit() }

    fun prettySlug(slug: String): String = slug
        .split('-')
        .filter { it.isNotBlank() }
        .joinToString(" ") { part ->
            part.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        }
}
