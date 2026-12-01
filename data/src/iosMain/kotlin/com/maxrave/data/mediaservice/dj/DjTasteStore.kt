package com.maxrave.data.mediaservice.dj

import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.mediaservice.djmix.DjTaste
import com.maxrave.logger.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile

/**
 * The listener's [DjTaste], kept in the settings store. Readers (the style chooser, the smart
 * next pick) read [taste] from any thread; every update makes a fresh copy, changes it and swaps
 * it in, so a reader never sees a map being changed under it.
 */
internal object DjTasteStore {
    private const val KEY = "dj_taste"
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val lock = Mutex()
    private var store: DataStoreManager? = null

    @Volatile
    var taste: DjTaste = DjTaste()
        private set

    fun init(dataStoreManager: DataStoreManager) {
        if (store != null) return
        store = dataStoreManager
        scope.launch {
            lock.withLock { taste = DjTaste.decode(dataStoreManager.getString(KEY).firstOrNull()) }
        }
    }

    fun update(
        why: String,
        block: DjTaste.() -> Unit,
    ) {
        scope.launch {
            lock.withLock {
                val next = DjTaste.decode(taste.encode())
                next.block()
                taste = next
                store?.putString(KEY, next.encode())
            }
            Logger.d("DjTaste", why)
        }
    }
}
