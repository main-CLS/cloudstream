package com.lagradost.cloudstream3.syncproviders

import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.removeKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.SimklSyncServices
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.isAudioType
import com.lagradost.cloudstream3.isAnimeOp
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.syncproviders.WatchlistFiles.Entry
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.DataStoreHelper.currentAccount
import com.lagradost.cloudstream3.utils.txt
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal object OfflineWatchlist {
    private fun path(profile: String) = "$profile/importedAnime"
    private fun progress(id: Int) = "$currentAccount/watchlistProgress/$id"

    // Keep export progress separate from the resume point (which can be the next episode).
    fun record(id: Int, total: Int, season: Int?, episode: Int) {
        if (total <= 0 || episode <= 0) return
        val key = progress(id)
        if ((getKey<List<Int>>(key)?.firstOrNull() ?: 0) < total) {
            setKey(key, listOf(total, season ?: 1, episode))
        }
    }

    private fun String?.number() = this?.toIntOrNull()?.takeIf { it > 0 }
    private val imdbPattern = Regex("tt[0-9]{5,12}")

    fun bookmarks(): List<Entry> = DataStoreHelper.getAllBookmarkedData()
        .sortedByDescending { it.latestUpdatedTime }.mapNotNull { item ->
            val id = item.id ?: return@mapNotNull null
            val type = item.type ?: return@mapNotNull null
            if (type == TvType.NSFW || type == TvType.Live || type.isAudioType()) return@mapNotNull null
            val state = DataStoreHelper.getResultWatchState(id)
            if (state == WatchType.NONE) return@mapNotNull null
            val ids = LoadResponse.readIdFromString(item.syncData?.get("simkl"))
            val mal = item.syncData?.get("mal").number() ?: ids[SimklSyncServices.Mal].number()
            val kind = when {
                mal != null || type.isAnimeOp() || type == TvType.AnimeMovie -> "anime"
                type.isMovieType() -> "movie"
                else -> "tv"
            }
            val saved = getKey<List<Int>>(progress(id))
            val resume = DataStoreHelper.getLastWatched(id)
            val previous = resume?.episode?.takeIf { it > 1 }?.minus(1)
            val episodes = when {
                state == WatchType.PLANTOWATCH -> 0
                type.isMovieType() && state == WatchType.COMPLETED -> 1
                else -> saved?.getOrNull(0) ?: previous ?: 0
            }
            Entry(
                item.name, state, mal, episodes, kind, item.year,
                ids[SimklSyncServices.Simkl].number(), ids[SimklSyncServices.Tmdb].number(),
                ids[SimklSyncServices.Imdb]?.takeIf { imdbPattern.matches(it) },
                saved?.getOrNull(1) ?: resume?.season ?: 1,
                (saved?.getOrNull(2) ?: previous)?.takeIf { episodes > 0 }
            )
        }

    @Serializable
    private data class Saved(val id: Int, val title: String, val state: Int, val episodes: Int)

    fun imported(profile: String): List<Entry> {
        val data = getKey<String>(path(profile)) ?: return emptyList()
        return runCatching {
            Json.decodeFromString<List<Saved>>(data).map {
                Entry(it.title, WatchType.fromInternalId(it.state), it.id, it.episodes)
            }
        }.getOrDefault(emptyList())
    }

    fun save(profile: String, entries: List<Entry>) {
        check(currentAccount == profile)
        if (entries.isEmpty()) {
            removeKey(path(profile))
        } else {
            val saved = entries.map { Saved(requireNotNull(it.mal), it.title, it.state.internalId, it.episodes) }
            setKey(path(profile), Json.encodeToString(saved))
        }
        check(imported(profile) == entries)
    }

    fun library(): List<SyncAPI.LibraryList> = imported(currentAccount).groupBy { it.state }
        .map { (state, rows) ->
            SyncAPI.LibraryList(txt(R.string.list_imported_status, txt(state.stringRes)), rows.map {
                SyncAPI.LibraryItem(
                    name = it.title, url = "https://myanimelist.net/anime/" + it.mal,
                    syncId = "imported-mal-" + it.mal, episodesCompleted = it.episodes,
                    episodesTotal = null, personalRating = null, lastUpdatedUnixTime = null,
                    apiName = "", type = TvType.Anime, posterUrl = null, posterHeaders = null,
                    quality = null, releaseDate = null
                )
            })
        }
}
