package com.suarez.coder.vps.routing

import org.json.JSONObject
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Remembers request parameters (such as `reasoning_effort`) that an `(endpoint, model)` rejected with HTTP 400,
 * so later calls omit them upfront instead of paying one failed round-trip per turn.
 */
class UnsupportedLlmParamCache {
    private val byTarget = ConcurrentHashMap<String, MutableSet<String>>()

    fun record(
        baseUrl: String,
        model: String,
        params: Collection<String>,
    ) {
        if (params.isEmpty()) return
        byTarget.computeIfAbsent(key(baseUrl, model)) { Collections.newSetFromMap(ConcurrentHashMap()) }.addAll(params)
    }

    fun unsupported(
        baseUrl: String,
        model: String,
    ): Set<String> = byTarget[key(baseUrl, model)]?.toSet().orEmpty()

    /** Removes cached unsupported params from [payload]; returns the names removed. */
    fun stripKnownUnsupported(
        baseUrl: String,
        model: String,
        payload: JSONObject,
    ): List<String> {
        val known = unsupported(baseUrl, model)
        if (known.isEmpty()) return emptyList()
        return known.filter { payload.has(it) }.onEach { payload.remove(it) }
    }

    companion object {
        fun key(
            baseUrl: String,
            model: String,
        ): String = "${baseUrl.trim().trimEnd('/').lowercase(Locale.ROOT)}|${model.trim().lowercase(Locale.ROOT)}"
    }
}
