package com.safad.bmsprobe

import kotlinx.coroutines.flow.MutableStateFlow

/** Where a venue's showtimes come from; BMS drives the WebView poller, District is plain HTTP. */
enum class VenueSource { BMS, DISTRICT }

data class Venue(
    val code: String,
    val name: String,
    val region: String,
    val slug: String,
    val source: VenueSource = VenueSource.BMS,
) {
    val isDistrict: Boolean get() = source == VenueSource.DISTRICT

    // BMS: …/cinemas/<region>/<slug>/buytickets/<CODE>
    // District: …/movies/<slug>-CD<id>  (slug already carries the -CD<id> suffix, code is CD<id>)
    val baseUrl: String
        get() = if (isDistrict) {
            "https://www.district.in/movies/$slug"
        } else {
            "https://in.bookmyshow.com/cinemas/$region/$slug/buytickets/$code"
        }

    /** [date] is yyyyMMdd everywhere in the app; District wants yyyy-MM-dd. */
    fun urlFor(date: String): String {
        if (!isDistrict) return "$baseUrl/$date"
        val dashed = if (date.length == 8 && date.all { it.isDigit() }) {
            "${date.substring(0, 4)}-${date.substring(4, 6)}-${date.substring(6, 8)}"
        } else date
        return "$baseUrl?fromdate=$dashed"
    }
}

/**
 * A BookMyShow movie. [code] is the language/format event (ET…), [group] is the
 * movie-level id (EG…). Venue pages expose both, and the group is what lets one
 * watch cover every language/format of the same film.
 */
data class Movie(
    val code: String,
    val group: String = "",
    val title: String,
    val slug: String = "",
    val region: String = "kochi",
    val source: VenueSource = VenueSource.BMS,
) {
    val key: String get() = group.ifBlank { code }
    fun url(): String =
        if (source == VenueSource.DISTRICT) {
            // slug holds the full last path segment, e.g. avengers-doomsday-movie-tickets-MV176735
            "https://www.district.in/movies/${slug.ifBlank { code }}"
        } else {
            "https://in.bookmyshow.com/movies/$region/${slug.ifBlank { "x" }}/$code"
        }

    /** fallback matcher when the group could not be resolved */
    fun titleKey(): String = title.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }
}

/** Seeded so an upgrade keeps watching exactly what v0.5 watched. District entries are the Kottakkal pair. */
val SEED_VENUES = listOf(
    Venue("PMCE", "Padma Cinema", "kochi", "padma-cinema-kochi"),
    Venue("SCKO", "Sarita Cinema", "kochi", "sarita-cinema-rgb-laser-4k-3d-atmos-kochi"),
    Venue("EVMK", "EVM Dolby Cinema", "kochi", "evm-dolby-cinema-fort-kochi"),
    Venue(
        "CD27908", "Leena Theatre, Kottakkal", "kottakkal",
        "leena-theatre-4k-3d-dolby-atmos-post-office-road-kottakkal-CD27908",
        VenueSource.DISTRICT,
    ),
    Venue(
        "CD24246", "Sangeeth Lumiere, Kottakkal", "kottakkal",
        "sangeeth-lumiere-dolby-atmos-vyapara-bhavan-road-kottakkal-CD24246",
        VenueSource.DISTRICT,
    ),
)

val SEED_DISTRICT_VENUES = SEED_VENUES.filter { it.isDistrict }

data class Match(
    val group: String,
    val title: String,
    val times: List<String>,
    val code: String = "",
)

data class VenueState(
    val code: String,
    val name: String,
    val source: VenueSource = VenueSource.BMS,
    val codes: List<String> = emptyList(),
    val status: String = "idle",
    val latencyMs: Long = 0,
    val lastAt: Long = 0,
    val hit: Boolean = false,
    val failures: Int = 0,
    val dateOpen: Boolean = false,
    val matches: List<Match> = emptyList(),
)

object WatchState {
    val running = MutableStateFlow(false)
    val venues = MutableStateFlow<List<VenueState>>(emptyList())
    val targetDate = MutableStateFlow("20261217")
    val intervalSec = MutableStateFlow(60)
    val lastCycleAt = MutableStateFlow(0L)
    val nextCycleAt = MutableStateFlow(0L)
    val degraded = MutableStateFlow(false)
    val alertText = MutableStateFlow("")

    /** bumped after a config save so the header/subtitle recomposes */
    val configVersion = MutableStateFlow(0)

    fun resetVenues(list: List<Venue>) {
        venues.value = list.map { VenueState(it.code, it.name, it.source) }
    }

    fun update(code: String, block: (VenueState) -> VenueState) {
        venues.value = venues.value.map { if (it.code == code) block(it) else it }
    }
}

fun humanDate(yyyymmdd: String): String = runCatching {
    val parser = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
    val out = java.text.SimpleDateFormat("EEE d MMM yyyy", java.util.Locale.US)
    out.format(parser.parse(yyyymmdd)!!)
}.getOrDefault(yyyymmdd)

fun humanDateShort(yyyymmdd: String): String = runCatching {
    val parser = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
    val out = java.text.SimpleDateFormat("d MMM", java.util.Locale.US)
    out.format(parser.parse(yyyymmdd)!!)
}.getOrDefault(yyyymmdd)
