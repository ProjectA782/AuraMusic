package com.aura.music.utils

import com.aura.music.db.entities.Song
import com.aura.spotify.models.SpotifyAlbum
import com.aura.spotify.models.SpotifyArtist
import com.aura.spotify.models.SpotifySimpleArtist
import com.aura.spotify.models.SpotifyTrack
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.ln
import kotlin.random.Random

/**
 * Per-profile taste learning + Reshuffle selection.
 *
 * Taste comes from the profile's own play history in its Room DB: liked songs and
 * accumulated play time per song, aggregated per artist. Reshuffle draws 60 songs
 * from that pool — favourites and most-played first, weighted by taste score so
 * every press lands a different order.
 */
object TasteEngine {

    const val RESHUFFLE_SIZE = 60

    /** A release earns the NEW badge only while it is this many days old or newer. */
    const val NEW_BADGE_MAX_DAYS = 10L

    data class TasteProfile(
        /** Songs the profile liked or played, best first. */
        val pool: List<Song>,
        /** Artist id (lowercased name key) -> taste weight, normalised to 0..1. */
        val artistWeights: Map<String, Double>,
        /** Artist names the profile listens to most, best first. */
        val topArtistNames: List<String>,
        /**
         * Spotify artist ids resolved for the top learned artists, keyed by lowercased
         * name. Local plays carry YouTube artist ids, so a Spotify lookup is needed
         * before related-artist/top-track expansion can run.
         */
        val spotifyArtistIds: Map<String, String> = emptyMap(),
    )

    fun learn(songs: List<Song>): TasteProfile {
        // Favourites and anything with real play time form the taste pool; episodes
        // and videos never belong in a music reshuffle.
        val pool = songs
            .filter { !it.song.isEpisode && !it.song.isVideo }
            .filter { it.song.liked || it.song.totalPlayTime > 0 }
            .sortedWith(
                compareByDescending<Song> { it.song.liked }
                    .thenByDescending { it.song.totalPlayTime },
            )

        val artistPlay = mutableMapOf<String, Long>()
        val artistName = mutableMapOf<String, String>()
        pool.forEach { song ->
            val isLiked = song.song.liked
            song.artists.forEach { artist ->
                val key = artist.name.lowercase()
                val weight = song.song.totalPlayTime + if (isLiked) LIKED_BONUS_MS else 0L
                artistPlay[key] = (artistPlay[key] ?: 0L) + weight
                artistName[key] = artist.name
            }
        }
        val max = artistPlay.values.maxOrNull()?.toDouble() ?: 1.0
        val weights = artistPlay.mapValues { (_, value) -> value.toDouble() / max }
        val topNames = artistPlay.entries
            .sortedByDescending { it.value }
            .take(TOP_ARTISTS_KEPT)
            .mapNotNull { artistName[it.key] }

        return TasteProfile(pool = pool, artistWeights = weights, topArtistNames = topNames)
    }

    /** Attaches Spotify artist ids resolved from [topArtistNames]; keeps the learned weights. */
    fun withSpotifySeeds(profile: TasteProfile, seeds: Map<String, String>): TasteProfile =
        profile.copy(spotifyArtistIds = profile.spotifyArtistIds + seeds)

    /**
     * Seeds a profile that has no local plays yet from Spotify's own top-artist ranking.
     * A freshly signed-in profile has nothing in its Room history, so without this the taste
     * pool — and with it For you and Reshuffle — stayed blank until the first play landed.
     */
    fun seedFromSpotifyArtists(profile: TasteProfile, artists: List<SpotifyArtist>): TasteProfile {
        if (artists.isEmpty()) return profile
        val weights = LinkedHashMap(profile.artistWeights)
        val ids = LinkedHashMap(profile.spotifyArtistIds)
        val names = profile.topArtistNames.toMutableList()
        artists.forEachIndexed { index, artist ->
            val key = artist.name.lowercase()
            if (key.isBlank()) return@forEachIndexed
            if (weights[key] == null) weights[key] = (1.0 - index * 0.05).coerceAtLeast(0.25)
            if (artist.id.isNotBlank() && ids[key] == null) ids[key] = artist.id
            if (artist.name in names) return@forEachIndexed
            names += artist.name
        }
        return profile.copy(
            artistWeights = weights,
            spotifyArtistIds = ids,
            topArtistNames = names.take(TOP_ARTISTS_KEPT),
        )
    }

    /** Spotify ids for the top learned artists, best first. */
    fun seedArtistIds(profile: TasteProfile): List<String> =
        profile.topArtistNames.mapNotNull { profile.spotifyArtistIds[it.lowercase()] }

    /** True when [artistId] is one of this profile's own top Spotify artists. */
    fun isSeedArtist(profile: TasteProfile, artistId: String?): Boolean =
        artistId != null && artistId.lowercase() in profile.spotifyArtistIds.values

    /** True when [name] is one of this profile's top artists (case-insensitive). */
    fun isTopArtist(profile: TasteProfile, name: String?): Boolean =
        name != null && name.lowercase() in profile.artistWeights

    /**
     * Picks [count] songs from the taste pool: taste-weighted sampling without
     * replacement, so favourites and heavy rotation surface often but the exact
     * 60 differ on every press.
     */
    fun reshuffle(profile: TasteProfile, count: Int = RESHUFFLE_SIZE): List<Song> {
        val candidates = profile.pool.toMutableList()
        if (candidates.isEmpty()) return emptyList()

        val picked = mutableListOf<Song>()
        while (picked.size < count && candidates.isNotEmpty()) {
            val totalWeight = candidates.sumOf { weightOf(it, profile) }
            if (totalWeight <= 0.0) break
            var roll = Random.nextDouble() * totalWeight
            var chosenIndex = candidates.lastIndex
            for ((index, song) in candidates.withIndex()) {
                roll -= weightOf(song, profile)
                if (roll <= 0.0) {
                    chosenIndex = index
                    break
                }
            }
            picked += candidates.removeAt(chosenIndex)
        }
        return picked
    }

    private fun weightOf(song: Song, profile: TasteProfile): Double {
        val artistSignal = song.artists.maxOfOrNull { artist ->
            profile.artistWeights[artist.name.lowercase()] ?: 0.0
        } ?: 0.0
        val playSignal = ln(1.0 + song.song.totalPlayTime / 60_000.0) // minutes, log-scaled
        val likedSignal = if (song.song.liked) LIKED_WEIGHT else 0.0
        return 0.25 + artistSignal + 0.35 * playSignal + likedSignal
    }

    /** True only when [releaseDate] parses and is within [NEW_BADGE_MAX_DAYS] of today. */
    fun isNewRelease(releaseDate: String?): Boolean {
        val date = parseReleaseDate(releaseDate) ?: return false
        val age = ChronoUnit.DAYS.between(date, LocalDate.now())
        return age in 0..NEW_BADGE_MAX_DAYS
    }

    fun parseReleaseDate(raw: String?): LocalDate? {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching {
            when (text.length) {
                4 -> LocalDate.of(text.toInt(), 1, 1)
                7 -> LocalDate.parse("${text}-01")
                else -> LocalDate.parse(text.take(10))
            }
        }.getOrNull()
    }

    /** How strongly a candidate matches this profile's taste. [whyFirst] artists score highest. */
    fun artistAffinity(
        profile: TasteProfile,
        artistIds: Collection<String?>,
        artistNames: Collection<String>,
    ): Int {
        val ids = artistIds.filterNotNull().map { it.lowercase() }.toSet()
        if (ids.isNotEmpty() && ids.any { it in profile.artistWeights }) return 3
        val nameKeys = artistNames.map { it.lowercase() }.toSet()
        if (nameKeys.any { it in profile.artistWeights }) return 2
        if (nameKeys.any { it in profile.topArtistNames.map(String::lowercase) }) return 1
        return 0
    }

    fun trackAffinity(profile: TasteProfile, track: SpotifyTrack): Int =
        artistAffinity(profile, track.artists.map { it.id }, track.artists.map { it.name })

    /** Affinity for a track card, by Spotify artist id first, then by name. */
    fun cardAffinity(
        profile: TasteProfile,
        artistIds: Collection<String?>,
        artistNames: Collection<String>,
    ): Int = artistAffinity(profile, artistIds, artistNames)

    fun albumAffinity(profile: TasteProfile, album: SpotifyAlbum): Int =
        artistAffinity(profile, album.artists.map { it.id }, album.artists.map { it.name })

    fun simpleArtistsAffinity(profile: TasteProfile, artists: List<SpotifySimpleArtist>): Int =
        artistAffinity(profile, artists.map { it.id }, artists.map { it.name })

    private const val LIKED_BONUS_MS = 300_000L // 5 minutes of play time per like
    private const val LIKED_WEIGHT = 1.5
    private const val TOP_ARTISTS_KEPT = 20
}
