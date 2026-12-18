package com.bobyl.tv.data.database

import android.content.Context
import com.bobyl.tv.data.BrowseLink
import com.bobyl.tv.data.CatalogFilm
import com.bobyl.tv.data.CatalogUrls
import com.bobyl.tv.data.FilmDetails
import com.bobyl.tv.data.Person
import com.bobyl.tv.data.ScheduleEntry
import com.bobyl.tv.data.historyFilmKey
import com.bobyl.tv.data.requirePersistablePublicUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Public descriptive metadata only. Playback URLs and account-derived fields are never serialized. */
internal class FilmMetadataStore(private val database: BobylDatabase) {
    companion object {
        // Leave one binding for the provider and stay below older SQLite's 999-variable limit.
        private const val FilmKeysPerQuery = 500
        @Volatile private var installed: FilmMetadataStore? = null
        fun from(context: Context) = FilmMetadataStore(AppStorage.database(context))
        fun install(store: FilmMetadataStore) { installed = store }
        fun currentOrNull(): FilmMetadataStore? = installed
        internal fun removeIfInstalled(store: FilmMetadataStore) { if (installed === store) installed = null }
    }
    suspend fun rememberFilms(provider: String, films: List<CatalogFilm>) = withContext(Dispatchers.IO) {
        val origin = CatalogUrls.provider(provider)
        if (!publicUrls(origin)) return@withContext
        val now = System.currentTimeMillis()
        val rows = films.asSequence()
            .filter { publicUrls(it.url, it.poster) }
            .map { film ->
                FilmRow(origin, filmKey(film.url.ifBlank { film.id }), film.id, film.url, film.title, film.poster,
                    film.metadata, film.badge, film.kind, film.rating, now)
            }
            .associateBy { it.filmKey }.values
        val batches = rows.chunked(FilmKeysPerQuery)
        val dao = database.storage()
        if (batches.all { dao.changedFilms(origin, it).isEmpty() }) return@withContext
        database.runInTransaction {
            // Recheck after acquiring the write transaction. Another load may have saved these rows.
            for (batch in batches) {
                val changed = dao.changedFilms(origin, batch)
                if (changed.isNotEmpty()) dao.putFilms(changed)
            }
        }
    }
    private fun StorageDao.changedFilms(provider: String, rows: List<FilmRow>): List<FilmRow> {
        val existing = films(provider, rows.map { it.filmKey }).associateBy { it.filmKey }
        return rows.filter { row ->
            existing[row.filmKey]?.copy(updatedAtMs = row.updatedAtMs) != row
        }
    }
    suspend fun readFilm(provider: String, reference: String): CatalogFilm? = withContext(Dispatchers.IO) {
        database.storage().film(CatalogUrls.provider(provider), filmKey(reference))?.let {
            CatalogFilm(it.id, it.url, it.title, it.poster, it.metadata, it.badge, it.kind, it.rating)
        }
    }
    suspend fun rememberDetails(provider: String, details: FilmDetails) = withContext(Dispatchers.IO) {
        if (details.id.isBlank()) return@withContext
        val origin = CatalogUrls.provider(provider)
        if (!publicUrls(origin)) return@withContext
        val row = FilmDetailsRow(origin, filmKey(details.id), detailsJson(details).toString(), 1, System.currentTimeMillis())
        val dao = database.storage()
        if (dao.details(origin, row.filmKey)?.copy(updatedAtMs = row.updatedAtMs) == row) return@withContext
        database.runInTransaction {
            if (dao.details(origin, row.filmKey)?.copy(updatedAtMs = row.updatedAtMs) != row) dao.putDetails(row)
        }
    }
    suspend fun readDetails(provider: String, reference: String): FilmDetails? = withContext(Dispatchers.IO) {
        database.storage().details(CatalogUrls.provider(provider), filmKey(reference))?.takeIf { it.codecVersion == 1 }
            ?.let { readDetailsJson(JSONObject(it.payload)) }
    }
    /** IO-only labels for old/incomplete history snapshots. Fresh membership is never inferred here. */
    internal fun historyLabels(provider: String, references: Set<String>): Map<String, Pair<String, String>> {
        if (references.isEmpty()) return emptyMap()
        val origin = CatalogUrls.provider(provider)
        val keysByReference = references.associateWith(::filmKey)
        val dao = database.storage()
        val labelsByKey = mutableMapOf<String, Pair<String, String>>()
        for (keys in keysByReference.values.distinct().chunked(FilmKeysPerQuery)) {
            val films = dao.filmHistoryLabels(origin, keys).associateBy { it.filmKey }
            val missingLabels = keys.filter { key ->
                val film = films[key]
                film == null || film.title.isBlank() || film.poster.isBlank()
            }
            val details = if (missingLabels.isEmpty()) emptyMap() else dao.filmDetailsForHistory(origin, missingLabels)
                .filter { it.codecVersion == 1 }.associateBy { it.filmKey }
            for (key in keys) {
                val film = films[key]
                val detail = details[key]?.let { JSONObject(it.payload) }
                if (film == null && detail == null) continue
                val title = film?.title?.takeIf { it.isNotBlank() } ?: detail?.optString("title").orEmpty()
                val poster = film?.poster?.takeIf { it.isNotBlank() } ?: detail?.optString("poster").orEmpty()
                labelsByKey[key] = title to poster
            }
        }
        return buildMap {
            for ((reference, key) in keysByReference) {
                labelsByKey[key]?.let { put(reference, it) }
            }
        }
    }
}

private fun filmKey(reference: String) = reference.takeIf { it.isNotBlank() && it.all(Char::isDigit) } ?: historyFilmKey(reference)
private fun strings(values: List<String>) = JSONArray().apply { values.forEach { put(it) } }
private fun publicUrls(vararg values: String): Boolean = try {
    values.forEach(::requirePersistablePublicUrl)
    true
} catch (_: Exception) { false }
private fun publicUrlOrBlank(value: String): String = value.takeIf { publicUrls(it) }.orEmpty()
private fun people(values: List<Person>) = JSONArray().apply { values.forEach { put(JSONObject()
    .put("name", it.name).put("photo", publicUrlOrBlank(it.photo)).put("job", it.job).put("url", publicUrlOrBlank(it.url))) } }
private fun films(values: List<CatalogFilm>) = JSONArray().apply { values.filter { publicUrls(it.url, it.poster) }.forEach { put(JSONObject()
    .put("id", it.id).put("url", it.url).put("title", it.title).put("poster", it.poster)
    .put("metadata", it.metadata).put("badge", it.badge).put("kind", it.kind).put("rating", it.rating)) } }
private fun detailsJson(value: FilmDetails) = JSONObject().put("title", value.title).put("originalTitle", value.originalTitle)
    .put("poster", publicUrlOrBlank(value.poster)).put("description", value.description).put("metadata", strings(value.metadata))
    .put("actors", people(value.actors)).put("creators", people(value.creators))
    .put("siteRating", value.siteRating).put("siteVotes", value.siteVotes)
    .put("collection", films(value.collection)).put("related", films(value.related))
    .put("fullPoster", publicUrlOrBlank(value.fullPoster)).put("id", value.id)
    .put("links", JSONArray().apply { value.links.filter { publicUrls(it.url) }.forEach { put(JSONObject().put("title", it.title).put("url", it.url)) } })
    .put("schedule", JSONArray().apply { value.schedule.forEach { put(JSONObject().put("id", it.id)
        .put("group", it.group).put("label", it.label).put("episode", it.episode)
        .put("title", it.title).put("releaseDate", it.releaseDate)) } })

private fun <T> JSONArray.values(transform: (JSONObject) -> T) = (0 until length()).map { transform(getJSONObject(it)) }
private fun JSONArray.stringValues() = (0 until length()).map { getString(it) }
private fun readPeople(array: JSONArray) = array.values { Person(it.getString("name"), it.getString("photo"), it.getString("job"), it.getString("url")) }
private fun readFilms(array: JSONArray) = array.values { CatalogFilm(it.getString("id"), it.getString("url"), it.getString("title"),
    it.getString("poster"), it.getString("metadata"), it.getString("badge"), it.getString("kind"), it.getString("rating")) }
private fun readDetailsJson(value: JSONObject) = FilmDetails(title = value.getString("title"), originalTitle = value.getString("originalTitle"),
    poster = value.getString("poster"), description = value.getString("description"), metadata = value.getJSONArray("metadata").stringValues(),
    actors = readPeople(value.getJSONArray("actors")), creators = readPeople(value.getJSONArray("creators")),
    siteRating = value.getString("siteRating"), siteVotes = value.getString("siteVotes"),
    collection = readFilms(value.getJSONArray("collection")), related = readFilms(value.getJSONArray("related")),
    fullPoster = value.getString("fullPoster"), id = value.getString("id"),
    links = value.getJSONArray("links").values { BrowseLink(it.getString("title"), it.getString("url")) },
    schedule = value.getJSONArray("schedule").values { ScheduleEntry(it.getString("group"), it.getString("label"),
        it.getString("id"), false, it.getString("episode"), it.getString("title"), it.getString("releaseDate")) })
