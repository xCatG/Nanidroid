package com.cattailsw.nanidroid.install

import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Remembers recent results admitted to copying, without retaining its URI. */
class ImportAttemptStore(
    private val read: suspend (String) -> Boolean,
    private val mark: suspend (String) -> Unit
) {
    private val mutex = Mutex()

    suspend fun consume(id: String): Boolean = mutex.withLock {
        if (read(id)) return@withLock false
        mark(id)
        true
    }

    suspend fun wasConsumed(id: String): Boolean = read(id)
    suspend fun markConsumed(id: String) = mutex.withLock { mark(id) }

    companion object {
        private fun recentIds(preferences: SharedPreferences): List<String> =
            preferences.getString("consumed_ids", null)?.split(',')
                ?: listOfNotNull(preferences.getString("consumed_id", null))

        fun fromPreferences(preferences: SharedPreferences) = ImportAttemptStore(
            read = { id ->
                withContext(Dispatchers.IO) {
                    id in recentIds(preferences)
                }
            },
            mark = { id ->
                withContext(Dispatchers.IO) {
                    synchronized(preferences) {
                        val recent = (recentIds(preferences).filter { it != id } + id).takeLast(32)
                        val editor = preferences.edit()
                            .remove("consumed_id")
                            .putString("consumed_ids", recent.joinToString(","))
                        check(editor.commit()) { "Unable to remember import attempt" }
                    }
                }
            }
        )
    }
}
