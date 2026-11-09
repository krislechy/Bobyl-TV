package com.bobyl.tv.data

import android.content.Context
import android.content.SharedPreferences
import com.bobyl.tv.data.database.AppStorage
import com.bobyl.tv.data.database.BobylDatabase
import com.bobyl.tv.data.database.HistoryRow
import com.bobyl.tv.data.database.PersonalRatingRow
import com.bobyl.tv.data.database.PlaybackSelectionRow
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URI
import java.nio.ByteBuffer

internal data class LocalDataSnapshot(
    val ratings: Map<String, Int>,
    val history: List<HistoryRow>,
    val selections: List<PlaybackSelectionRow>,
    val preferences: Map<String, Any>,
)

internal enum class BackupPreferencesResult { None, Restored, Failed }

internal data class LocalDataRestoreResult(
    val preferences: BackupPreferencesResult,
    val historyIncluded: Boolean,
)

/** Portable user data only. Callers own the IO dispatcher and the destination account fence. */
internal class LocalDataBackup(private val database: BobylDatabase, private val preferences: SharedPreferences) {
    constructor(context: Context) : this(
        AppStorage.database(context),
        context.getSharedPreferences("${context.packageName}_preferences", Context.MODE_PRIVATE),
    )

    fun snapshot(owner: PersonalRatingOwner): ByteArray {
        val snapshot = database.runInTransaction<LocalDataSnapshot> {
            val dao = database.storage()
            val ratingRows = dao.ratingsForBackup(PersonalRatings.storageProvider(owner), owner.namespace, !owner.isGuest, MaxRows + 1)
            val historyRows = dao.historyForBackup(MaxRows + 1)
            val selections = dao.selectionsForBackup(MaxRows + 1)
            require(ratingRows.size <= MaxRows && historyRows.size <= MaxRows && selections.size <= MaxRows)
            val ratings = ratingRows.asSequence().filter { validId(it.filmId) && it.value in 1..10 }
                .distinctBy { it.filmId }.associate { it.filmId to it.value }
            val history = historyRows.mapNotNull(::portableHistory)
            val safeSelections = selections.filter { selection ->
                validId(selection.filmId) && listOf(selection.voice, selection.season, selection.episode)
                    .all { it.length <= MaxField } && selection.updatedAtMs in 0..MaxTimestamp
            }
            LocalDataSnapshot(ratings, history, safeSelections, readPreferences(preferences))
        }
        return encode(snapshot)
    }

    fun restore(owner: PersonalRatingOwner, snapshot: LocalDataSnapshot): LocalDataRestoreResult {
        database.runInTransaction {
            val dao = database.storage()
            val provider = PersonalRatings.storageProvider(owner)
            val historyByOrigin = snapshot.history.groupBy { it.provider }
            dao.putRatings(snapshot.ratings.map { (id, value) -> PersonalRatingRow(provider, owner.namespace, id, value) })
            for ((origin, rows) in historyByOrigin) {
                var rank = dao.historyRank(origin)
                for (incoming in rows.asReversed()) {
                    val local = dao.historyRecord(origin, incoming.recordId)
                    if (local == null || incoming.updated > local.updated) {
                        dao.putHistory(incoming.copy(rank = ++rank, poster = local?.poster.orEmpty(),
                            playerPackage = local?.playerPackage.orEmpty()))
                    }
                }
                dao.trimImportedHistory(origin)
            }
            for (incoming in snapshot.selections) {
                val local = dao.selection(incoming.filmId)
                if (local == null || incoming.updatedAtMs > local.updatedAtMs) dao.putSelection(incoming)
            }
        }
        val historyIncluded = snapshot.history.isNotEmpty()
        if (snapshot.preferences.isEmpty()) return LocalDataRestoreResult(BackupPreferencesResult.None, historyIncluded)
        // Preferences are a separate store. Report a failure there even after a successful Room commit.
        val committed = runCatching {
            val editor = preferences.edit()
            for ((key, value) in snapshot.preferences) {
                when (value) {
                    is Boolean -> editor.putBoolean(key, value)
                    is Int -> editor.putInt(key, value)
                    is String -> editor.putString(key, value)
                }
            }
            editor.commit()
        }.getOrDefault(false)
        return LocalDataRestoreResult(
            if (committed) BackupPreferencesResult.Restored else BackupPreferencesResult.Failed,
            historyIncluded,
        )
    }

    companion object {
        const val Extension = "bobylbackup"
        private const val Format = "com.bobyl.tv.local-backup"
        private const val Version = 1
        private const val MaxRows = 10_000
        private const val MaxBytes = 8 * 1024 * 1024
        private const val MaxField = 128
        private const val MaxUrl = 2048
        private const val MaxTimestamp = 4_102_444_800_000L // 2100-01-01 UTC
        private const val MaxPosition = 2_592_000_000L // 30 days
        private val detailPath = Regex("/[0-9]+-[^/]+\\.html$")
        private val intOptions = mapOf(
            "startupScreen" to setOf(0, 1, 3, 4, 6, 7, 8),
            "cacheMinutes" to setOf(0, 15, 30, 60, 180, 360, 1440),
            "mxDecoder" to setOf(0, 1, 2, 4),
            "catalogColumns" to (1..12).toSet(),
        )
        private val booleanOptions = setOf("episodeRelay", "autoNext", "selectSubtitles", "localSubtitles", "externalDownload")
        private val qualityOptions = setOf("ask", "max", "360p", "480p", "720p", "1080p", "1080p Ultra")

        fun decode(input: InputStream): LocalDataSnapshot {
            val buffer = ByteArray(8192)
            val bytes = ByteArrayOutputStream()
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(count > 0 && bytes.size() + count <= MaxBytes)
                bytes.write(buffer, 0, count)
            }
            val json = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
            requireShallowJson(json)
            val tokener = JSONTokener(json)
            val root = tokener.nextValue() as? JSONObject ?: error("Invalid backup")
            require(tokener.nextClean() == '\u0000')
            require(root.get("format") == Format && root.get("version") == Version)
            val ratings = root.rows("ratings").associateUnique { row ->
                val id = row.string("film", MaxField)
                require(validId(id))
                id to row.number("value", 1L..10L).toInt()
            }
            val history = root.rows("history").map(::decodeHistory)
            require(history.distinctBy { it.provider to it.recordId }.size == history.size)
            require(history.groupingBy { it.provider }.eachCount().values.all { it <= 500 })
            val selections = root.rows("selections").map { row ->
                val id = row.string("film", MaxField)
                require(validId(id))
                PlaybackSelectionRow(id, row.string("voice"), row.string("season"), row.string("episode"),
                    row.number("updated", 0..MaxTimestamp))
            }
            require(selections.distinctBy { it.filmId }.size == selections.size)
            val options = root.getJSONObject("settings")
            val settings = options.keys().asSequence().associateWith { key ->
                options.get(key).also { require(validPreference(key, it)) }
            }
            return LocalDataSnapshot(ratings, history, selections, settings)
        }

        private fun encode(snapshot: LocalDataSnapshot): ByteArray {
            val ratings = snapshot.ratings.map { (id, value) -> JSONObject().put("film", id).put("value", value) }
            val selections = snapshot.selections.map { row -> JSONObject().put("film", row.filmId).put("voice", row.voice)
                .put("season", row.season).put("episode", row.episode).put("updated", row.updatedAtMs) }
            val bytes = JSONObject().put("format", Format).put("version", Version)
                .put("ratings", JSONArray(ratings)).put("history", JSONArray(snapshot.history.map(::encodeHistory)))
                .put("selections", JSONArray(selections)).put("settings", JSONObject(snapshot.preferences))
                .toString().toByteArray(Charsets.UTF_8)
            require(bytes.size <= MaxBytes)
            return bytes
        }

        private fun encodeHistory(row: HistoryRow) = JSONObject()
            .put("provider", row.provider).put("record", row.recordId).put("url", row.url).put("title", row.title)
            .put("voice", row.voice).put("season", row.season).put("episode", row.episode)
            .put("position", row.positionMs).put("updated", row.updated).put("quality", row.quality)
            .put("subtitle", row.subtitle).put("decoder", row.decoder).put("watched", row.watched)

        private fun decodeHistory(row: JSONObject): HistoryRow {
            val provider = row.string("provider", MaxUrl)
            val url = row.string("url", MaxUrl)
            val recordId = row.string("record")
            require(recordId.isNotBlank() && detailUrl(provider, url) == url)
            return HistoryRow(provider, recordId, historyFilmKey(url), url, row.string("title", 512), "",
                row.string("voice"), row.string("season"), row.string("episode"), row.number("position", 0..MaxPosition),
                row.number("updated", 0..MaxTimestamp), row.string("quality"), row.string("subtitle"), "",
                row.number("decoder", 0..4L).toInt(), row.get("watched") as Boolean, 0)
        }

        private fun portableHistory(row: HistoryRow): HistoryRow? {
            val url = detailUrl(row.provider, row.url) ?: return null
            if (row.recordId.isBlank() || row.recordId.length > MaxField || row.positionMs !in 0..MaxPosition ||
                row.updated !in 0..MaxTimestamp) return null
            return row.copy(url = url, poster = "", title = row.title.take(512),
                voice = row.voice.take(MaxField), season = row.season.take(MaxField), episode = row.episode.take(MaxField),
                quality = row.quality.take(MaxField), subtitle = row.subtitle.take(MaxField),
                decoder = row.decoder.coerceIn(0, 4), playerPackage = "")
        }

        private fun detailUrl(provider: String, value: String): String? {
            val url = cleanHttpsUrl(value) ?: return null
            val uri = URI(url)
            return url.takeIf { provider == "https://${uri.rawAuthority}/" && detailPath.containsMatchIn(uri.path) }
        }

        private fun cleanHttpsUrl(value: String): String? = runCatching {
            val uri = URI(value)
            require(value.length <= MaxUrl && uri.scheme == "https" && !uri.host.isNullOrBlank() &&
                uri.rawUserInfo == null && uri.path.startsWith('/') && uri.path.none { it == '\\' || it.isISOControl() } &&
                uri.path.split('/').none { it == "." || it == ".." })
            "https://${uri.rawAuthority}${uri.rawPath}"
        }.getOrNull()

        private fun validId(id: String): Boolean = id.isNotEmpty() && id.length <= MaxField && id.all { it in '0'..'9' }

        private fun validPreference(key: String, value: Any): Boolean = when {
            key in intOptions -> value is Int && value in intOptions.getValue(key)
            key == "defaultQuality" -> value is String && value in qualityOptions
            key in booleanOptions -> value is Boolean
            else -> false
        }

        private fun readPreferences(preferences: SharedPreferences): Map<String, Any> =
            (intOptions.keys + booleanOptions + "defaultQuality").mapNotNull { key ->
                if (!preferences.contains(key)) return@mapNotNull null
                val value = runCatching {
                    when {
                        key in intOptions -> preferences.getInt(key, 0)
                        key in booleanOptions -> preferences.getBoolean(key, false)
                        else -> preferences.getString(key, null)
                    }
                }.getOrNull()
                value?.takeIf { validPreference(key, it) }?.let { key to it }
            }.toMap()

        private fun requireShallowJson(json: String) {
            // Bound recursive parsing before passing USB data to JSONTokener.
            var depth = 0
            var quoted = false
            var escaped = false
            for (char in json) {
                if (quoted) {
                    if (escaped) escaped = false
                    else if (char == '\\') escaped = true
                    else if (char == '"') quoted = false
                } else when (char) {
                    '"' -> quoted = true
                    '{', '[' -> require(++depth <= 8)
                    '}', ']' -> require(--depth >= 0)
                    '\'', '#', '/' -> error("Invalid backup JSON")
                }
            }
            require(depth == 0 && !quoted)
        }

        private fun JSONObject.rows(key: String): List<JSONObject> {
            val array = getJSONArray(key)
            require(array.length() <= MaxRows)
            return List(array.length()) { array.getJSONObject(it) }
        }

        private fun JSONObject.string(key: String, max: Int = MaxField): String =
            (get(key) as String).also { require(it.length <= max) }

        private fun JSONObject.number(key: String, range: LongRange): Long {
            val value = get(key)
            require(value is Int || value is Long)
            return (value as Number).toLong().also { require(it in range) }
        }

        private inline fun <T, K, V> List<T>.associateUnique(transform: (T) -> Pair<K, V>): Map<K, V> =
            associate(transform).also { require(it.size == size) }
    }
}
