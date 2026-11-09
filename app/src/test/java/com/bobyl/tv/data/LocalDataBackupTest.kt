package com.bobyl.tv.data

import android.content.Context
import com.bobyl.tv.BackupAction
import com.bobyl.tv.BackupFileLocation
import com.bobyl.tv.data.database.PlaybackSelectionRow
import com.bobyl.tv.data.database.RoomTestBase
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LocalDataBackupTest : RoomTestBase() {
    private val provider = "https://backup.example/"
    private val mirror = "https://mirror.example/"
    private fun owner(id: Int, origin: String = provider) =
        PersonalRatingOwner.fromCookies(origin, "dle_user_id=$id; dle_password=fixture")
    private fun record(id: String, updated: Long, position: Long) =
        WatchRecord(id, "${provider}films/$id-film.html", "Фильм $id", "", "", "", "", position, updated)

    @Test fun roundTripRestoresPortableFieldsAndKeepsNewerLocalHistoryAndSelections() = io {
        val source = context.getSharedPreferences("backup_source", Context.MODE_PRIVATE)
        val target = context.getSharedPreferences("backup_target", Context.MODE_PRIVATE)
        source.edit().putInt("catalogColumns", 9).putBoolean("autoNext", true)
            .putString("ownProvider", "do-not-export-mirror").putString("password", "do-not-export-secret").commit()
        val a = owner(42)
        val b = owner(43)
        val ratings = PersonalRatings.withDatabase(database)
        ratings.save(a, "42", 8, { a }) { Unit }
        ratings.save(b, "43", 5, { b }) { Unit }
        val history = WatchHistory.withDatabase(database, provider)
        history.put(record("42", 10, 12_000).copy(
            url = "${provider}films/42-film.html?token=hidden-film-token#fragment",
            poster = "https://images.example/poster.jpg?sig=hidden-poster-token",
            playerPackage = "private.player",
            watched = true,
        ))
        history.put(record("43", 15, 15_000))
        database.storage().putSelection(PlaybackSelectionRow("42", "7", "2", "3", 10))
        database.storage().putSelection(PlaybackSelectionRow("43", "8", "2", "4", 15))
        val encoded = LocalDataBackup(database, source).snapshot(owner(42, mirror))
        val text = encoded.toString(Charsets.UTF_8)
        for (secret in listOf(a.namespace, b.namespace, "private.player", "do-not-export", "hidden-film-token", "hidden-poster-token")) {
            assertFalse(text.contains(secret))
        }
        val snapshot = LocalDataBackup.decode(encoded.inputStream())
        assertEquals(mapOf("42" to 8), snapshot.ratings)
        assertEquals(mapOf("catalogColumns" to 9, "autoNext" to true), snapshot.preferences)
        history.put(record("42", 5, 500).copy(poster = "https://local.example/poster.jpg", playerPackage = "local.player"))
        history.put(record("43", 30, 30_000))
        database.storage().putSelection(PlaybackSelectionRow("43", "9", "2", "5", 30))
        target.edit().putString("ownProvider", "target-mirror").commit()
        val restored = LocalDataBackup(database, target).restore(b, snapshot)
        assertEquals(BackupPreferencesResult.Restored, restored.preferences)
        assertTrue(restored.historyIncluded)
        assertEquals(8, ratings.read(owner(43, mirror), "42"))
        assertEquals(5, ratings.read(b, "43"))
        assertEquals(8, ratings.read(a, "42"))
        assertEquals(12_000L, history.find("42")!!.positionMs)
        assertEquals("${provider}films/42-film.html", history.find("42")!!.url)
        assertEquals("https://local.example/poster.jpg", history.find("42")!!.poster)
        assertEquals("local.player", history.find("42")!!.playerPackage)
        assertTrue(history.find("42")!!.watched)
        assertEquals(30_000L, history.find("43")!!.positionMs)
        assertEquals("9", database.storage().selection("43")!!.voice)
        assertEquals("target-mirror", target.getString("ownProvider", null))
        assertEquals(9, target.getInt("catalogColumns", 0))
        assertTrue(target.getBoolean("autoNext", false))
    }

    @Test fun rejectsWrongFormatVersionUnsafeUrlAndDisallowedPreferencesBeforeRestore() = io {
        val options = context.getSharedPreferences("backup_invalid", Context.MODE_PRIVATE)
        val a = owner(42)
        val ratings = PersonalRatings.withDatabase(database)
        ratings.save(a, "42", 7, { a }) { Unit }
        WatchHistory.withDatabase(database, provider).put(record("42", 10, 1000))
        val valid = LocalDataBackup(database, options).snapshot(a).toString(Charsets.UTF_8)
        val invalid = listOf(
            JSONObject(valid).put("format", "other.application"),
            JSONObject(valid).put("version", 2),
            JSONObject(valid).put("settings", JSONObject().put("ownProvider", "https://unsafe.example/")),
            JSONObject(valid).also {
                it.getJSONArray("history").getJSONObject(0).put("url", "${provider}films/42-film.html?token=bad")
            },
            JSONObject(valid).also {
                it.getJSONArray("history").getJSONObject(0).put("url", "${mirror}films/42-film.html")
            },
        )
        for (document in invalid) {
            assertTrue(runCatching { LocalDataBackup.decode(document.toString().byteInputStream()) }.isFailure)
        }
        assertEquals(7, ratings.read(a, "42"))
        assertFalse(options.contains("ownProvider"))
        assertEquals(1000L, WatchHistory.withDatabase(database, provider).find("42")!!.positionMs)
    }

    @Test fun tvPickerSavesDistinctFilesAndListsOnlyBackupFilesForImport() = io {
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "backup-picker-").toFile()
        try {
            val root = BackupFileLocation.root(directory)
            File(directory, "notes.txt").writeText("not a backup")
            File(directory, "nested").mkdir()
            val one = root.save("first".toByteArray())
            val two = root.save("second".toByteArray())
            assertNotEquals(one, two)
            val importRows = root.children(BackupAction.Import).associateBy { it.file.name }
            assertEquals(setOf("nested", one, two), importRows.keys)
            assertEquals("first", importRows.getValue(one).read { it.reader().readText() })
            assertEquals("second", importRows.getValue(two).read { it.reader().readText() })
            assertEquals(root, importRows.getValue("nested").parent())
            assertEquals(listOf("nested"), root.children(BackupAction.Export).map { it.file.name })
            assertTrue(runCatching { importRows.getValue("nested").read { it.read() } }.isFailure)
        } finally { directory.deleteRecursively() }
    }
}
