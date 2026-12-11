package com.suarez.coder.data

import android.content.SharedPreferences
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Read-through cache over [delegate] (EncryptedSharedPreferences decrypts on every get; the agent reads dozens of
 * settings per step). Every value is decrypted once at startup; writes update the cache and the backing store
 * together. One instance per process is shared by every [Settings] object, so a worker's write is seen by the UI.
 *
 * [version] increases on every committed write: the UI observes it instead of a hand-bumped counter.
 */
class CachingSharedPreferences(private val delegate: SharedPreferences) : SharedPreferences {
    private val cache = ConcurrentHashMap<String, Any>()
    private val removed = Any()
    private val listeners = CopyOnWriteArrayList<SharedPreferences.OnSharedPreferenceChangeListener>()
    private val counter = AtomicLong(0)
    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version.asStateFlow()

    init {
        runCatching { delegate.all }.getOrNull()?.forEach { (k, v) -> if (v != null) cache[k] = v }
    }

    private fun raw(key: String): Any? = cache[key]?.takeIf { it !== removed }

    override fun getAll(): MutableMap<String, *> = HashMap<String, Any?>().apply {
        cache.forEach { (k, v) -> if (v !== removed) put(k, v) }
    }

    override fun getString(key: String, defValue: String?): String? = raw(key) as? String ?: defValue

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
        (raw(key) as? Set<String>)?.toMutableSet() ?: defValues

    override fun getInt(key: String, defValue: Int): Int = (raw(key) as? Number)?.toInt() ?: defValue

    override fun getLong(key: String, defValue: Long): Long = (raw(key) as? Number)?.toLong() ?: defValue

    override fun getFloat(key: String, defValue: Float): Float = (raw(key) as? Number)?.toFloat() ?: defValue

    override fun getBoolean(key: String, defValue: Boolean): Boolean = raw(key) as? Boolean ?: defValue

    override fun contains(key: String): Boolean = raw(key) != null

    override fun edit(): SharedPreferences.Editor = CachingEditor(delegate.edit())

    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        listeners += listener
    }

    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        listeners -= listener
    }

    private inner class CachingEditor(private val inner: SharedPreferences.Editor) : SharedPreferences.Editor {
        private val pending = LinkedHashMap<String, Any>()
        private var clear = false

        private fun stage(key: String, value: Any?): SharedPreferences.Editor {
            pending[key] = value ?: removed
            return this
        }

        override fun putString(key: String, value: String?) = stage(key, value).also { inner.putString(key, value) }
        override fun putStringSet(key: String, values: MutableSet<String>?) =
            stage(key, values?.toSet()).also { inner.putStringSet(key, values) }
        override fun putInt(key: String, value: Int) = stage(key, value).also { inner.putInt(key, value) }
        override fun putLong(key: String, value: Long) = stage(key, value).also { inner.putLong(key, value) }
        override fun putFloat(key: String, value: Float) = stage(key, value).also { inner.putFloat(key, value) }
        override fun putBoolean(key: String, value: Boolean) = stage(key, value).also { inner.putBoolean(key, value) }
        override fun remove(key: String) = stage(key, null).also { inner.remove(key) }
        override fun clear(): SharedPreferences.Editor {
            clear = true
            inner.clear()
            return this
        }

        private fun publish() {
            if (clear) cache.clear()
            val changed = pending.keys.toList()
            pending.forEach { (k, v) -> if (v === removed) cache.remove(k) else cache[k] = v }
            pending.clear()
            _version.value = counter.incrementAndGet()
            changed.forEach { k -> listeners.forEach { l -> runCatching { l.onSharedPreferenceChanged(this@CachingSharedPreferences, k) } } }
        }

        override fun commit(): Boolean {
            val ok = inner.commit()
            if (ok) publish()
            return ok
        }

        override fun apply() {
            // The cache is updated at once (reads see the new value immediately); the disk write is async.
            publish()
            inner.apply()
        }
    }
}
