package com.bobyl.tv.data

import android.content.Context
import android.webkit.CookieManager
import com.bobyl.tv.data.database.AppStorage
import com.bobyl.tv.data.database.BobylDatabase
import com.bobyl.tv.data.database.LegacyRatingRow
import com.bobyl.tv.data.database.PersonalRatingRow
import com.bobyl.tv.data.database.StorageMeta
import kotlinx.coroutines.CancellationException
import java.net.URI
import java.security.MessageDigest

/** Stable account namespace, independent of login spelling, password and process session tokens. */
@ConsistentCopyVisibility
internal data class PersonalRatingOwner private constructor(val provider: String, val namespace: String) {
    val isGuest: Boolean get() = namespace == "guest"

    companion object {
        /** The caller holds the account session guard for this operation. */
        fun readCurrent(session: AccountSession, sessions: AccountSessionGuard): PersonalRatingOwner {
            val (_, cookies) = sessions.requestCookies(session.provider) {
                CookieManager.getInstance().getCookie(session.provider).orEmpty()
            }
            return fromCookies(session.provider, cookies)
        }

        fun fromCookies(provider: String, header: String): PersonalRatingOwner {
            val origin = CatalogUrls.provider(provider)
            val credentials = AccountSessionGuard.credentials(header)
            val user = credentials[0]
            val password = credentials[1]
            fun absent(value: String) = value.isBlank() || value.equals("deleted", ignoreCase = true)
            if (absent(user) && absent(password)) return PersonalRatingOwner(origin, "guest")
            check(user.matches(Regex("[0-9]+")) && user.trimStart('0').isNotEmpty() &&
                !absent(password) && password.none { it == '\r' || it == '\n' }) {
                "Не удалось определить учётную запись для личных оценок. Выполните вход заново."
            }
            val id = user.trimStart('0')
            val digest = MessageDigest.getInstance("SHA-256").digest("dle-user:$id".toByteArray(Charsets.UTF_8))
                .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
            return PersonalRatingOwner(origin, "user-$digest")
        }
    }
}

internal data class PersonalRatingReading(val owner: PersonalRatingOwner, val value: Int)

internal sealed interface LegacyRatingImportResult {
    data object AlreadyImported : LegacyRatingImportResult
    data object Empty : LegacyRatingImportResult
    data class Imported(val count: Int) : LegacyRatingImportResult
}

/** Reads and accepted writes are owned by IO callers. */
internal class PersonalRatings private constructor(private val database: BobylDatabase) {
    constructor(context: Context) : this(AppStorage.database(context))
    companion object {
        // This sentinel cannot be produced by CatalogUrls.provider.
        private const val AccountStorageProvider = "account"
        private const val ArchiveImportMarker = "personal_ratings_archive_claim_v1"

        internal fun withDatabase(database: BobylDatabase) = PersonalRatings(database)
        fun storageProvider(owner: PersonalRatingOwner): String = if (owner.isGuest) owner.provider else AccountStorageProvider
        fun filmId(reference: String): String = reference.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
            ?: Regex("/(\\d+)-").find(URI(reference).path.orEmpty())?.groupValues?.get(1)
            ?: error("Не удалось определить фильм для оценки. Откройте его карточку и повторите попытку.")
    }

    fun read(owner: PersonalRatingOwner, reference: String): Int {
        val id = filmId(reference)
        val dao = database.storage()
        val value = if (owner.isGuest) dao.rating(owner.provider, owner.namespace, id)
        else dao.accountRating(AccountStorageProvider, owner.namespace, id)
        return (value ?: 0).coerceIn(0, 10)
    }

    fun importArchive(owner: PersonalRatingOwner): LegacyRatingImportResult {
        check(!owner.isGuest) { "Войдите в аккаунт, чтобы перенести оценки." }
        return database.runInTransaction<LegacyRatingImportResult> {
            val dao = database.storage()
            if (dao.meta(ArchiveImportMarker) != null) return@runInTransaction LegacyRatingImportResult.AlreadyImported
            val scores = archiveScores(owner, dao.archivedRatings())
            if (scores.isEmpty()) return@runInTransaction LegacyRatingImportResult.Empty
            dao.putRatings(scores.map { (id, value) -> PersonalRatingRow(AccountStorageProvider, owner.namespace, id, value) })
            dao.putMeta(StorageMeta(ArchiveImportMarker, "complete"))
            LegacyRatingImportResult.Imported(scores.size)
        }
    }

    fun archiveImportUnavailable(owner: PersonalRatingOwner): LegacyRatingImportResult? {
        val dao = database.storage()
        if (dao.meta(ArchiveImportMarker) != null) return LegacyRatingImportResult.AlreadyImported
        return LegacyRatingImportResult.Empty.takeIf { archiveScores(owner, dao.archivedRatings()).isEmpty() }
    }

    private fun archiveScores(owner: PersonalRatingOwner, rows: List<LegacyRatingRow>): Map<String, Int> {
        val scores = mutableMapOf<String, Int>()
        // The archive is ordered by key. Prioritize this mirror when old mirrors disagree.
        for ((key, value) in rows) {
            val provider = key.substringBeforeLast('|', missingDelimiterValue = "")
            val id = key.substringAfterLast('|', missingDelimiterValue = "")
            if (value !in 1..10 || id.isEmpty() || id.any { it !in '0'..'9' } ||
                runCatching { CatalogUrls.provider(provider) }.getOrNull() != provider) continue
            if (provider == owner.provider || id !in scores) scores[id] = value
        }
        return scores
    }

    suspend fun <T> save(expectedOwner: PersonalRatingOwner, reference: String, value: Int,
        currentOwner: () -> PersonalRatingOwner, submit: suspend () -> T): T {
        require(value in 1..10)
        val destination = PersonalRatingRow(storageProvider(expectedOwner), expectedOwner.namespace, filmId(reference), value)
        val capturedOwner = currentOwner()
        check(capturedOwner == expectedOwner) { "Учётная запись изменилась. Откройте карточку фильма заново." }
        val result = submit()
        // Destination was fixed before HTTP. A later cookie change cannot reattribute this value.
        try { database.runInTransaction { database.storage().putRating(destination) } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { throw IllegalStateException("Оценка отправлена, но не удалось сохранить её на устройстве.", failure) }
        return result
    }
}
