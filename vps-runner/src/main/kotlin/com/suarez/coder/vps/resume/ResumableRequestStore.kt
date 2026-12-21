package com.suarez.coder.vps.resume

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * BugReport-20261220-02: keeps the job request of every running or queued job, with every secret removed, so a job
 * that a runner restart interrupts can be started again with `POST /v2/jobs/{id}/resume`.
 *
 * Secrets (GitHub tokens, model API keys) are never written: the caller sends them again in the resume body, or the
 * runner resolves them from its own environment. A request that held no secret can be resumed by the runner itself.
 */
class ResumableRequestStore(
    private val dir: File,
) {
    data class Stored(
        val request: JSONObject,
        /** True when a secret was removed, so a resume needs the caller to send it again. */
        val secretsRemoved: Boolean,
    )

    private val lock = Any()

    fun save(
        jobId: String,
        request: JSONObject,
    ) {
        val id = safeId(jobId) ?: return
        val (redacted, removed) = stripSecrets(request)
        val payload = JSONObject().put("request", redacted).put("secretsRemoved", removed)
        synchronized(lock) {
            runCatching {
                dir.mkdirs()
                val target = File(dir, "$id.json")
                val tmp = File(dir, "$id.json.tmp")
                tmp.writeText(payload.toString())
                try {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }.onFailure { System.err.println("[resumable-requests] save skipped: ${it.javaClass.simpleName}") }
        }
    }

    fun get(jobId: String): Stored? {
        val id = safeId(jobId) ?: return null
        val file = File(dir, "$id.json")
        if (!file.isFile) return null
        return runCatching {
            val obj = JSONObject(file.readText())
            Stored(obj.optJSONObject("request") ?: return null, obj.optBoolean("secretsRemoved", true))
        }.getOrNull()
    }

    fun remove(jobId: String) {
        val id = safeId(jobId) ?: return
        synchronized(lock) { runCatching { File(dir, "$id.json").delete() } }
    }

    companion object {
        private val SAFE_ID = Regex("^[A-Za-z0-9_-]{1,64}$")

        /** Keys whose values are credentials, compared case-insensitively at any depth. */
        val SECRET_KEYS: Set<String> =
            setOf("githubtoken", "ghtoken", "apikey", "api_key", "token", "accesstoken", "authorization", "secret", "password")

        private fun safeId(jobId: String): String? = jobId.trim().takeIf { SAFE_ID.matches(it) }

        /** Returns a deep copy of [source] without secret values, and whether any non-blank secret was removed. */
        fun stripSecrets(source: JSONObject): Pair<JSONObject, Boolean> {
            var removed = false

            fun copy(value: Any?): Any? =
                when (value) {
                    is JSONObject -> {
                        val out = JSONObject()
                        for (key in value.keys()) {
                            val child = value.opt(key)
                            if (key.lowercase() in SECRET_KEYS) {
                                if (child != null && child != JSONObject.NULL && child.toString().isNotBlank()) removed = true
                                continue
                            }
                            out.put(key, copy(child))
                        }
                        out
                    }
                    is JSONArray -> JSONArray().also { arr -> for (i in 0 until value.length()) arr.put(copy(value.opt(i))) }
                    else -> value
                }
            return (copy(source) as JSONObject) to removed
        }

        /**
         * Builds the request for a resumed job: the stored request, then the checkpoint's branch and prompt when the
         * job had saved work, then whatever the caller sent (its keys win, so model keys and bindings can be refilled).
         */
        fun mergeForResume(
            stored: JSONObject?,
            checkpointRequest: JobResumeService.ResumeRequest?,
            body: JSONObject,
            sourceJobId: String,
        ): JSONObject {
            val merged = JSONObject(stored?.toString() ?: "{}")
            if (checkpointRequest != null) {
                merged.put("repo", checkpointRequest.repo)
                merged.put("baseBranch", checkpointRequest.baseBranch)
                merged.put("newBranch", checkpointRequest.newBranch)
                merged.put("prompt", checkpointRequest.prompt)
                merged.put("resumeHeadSha", checkpointRequest.headSha)
            }
            for (key in body.keys()) merged.put(key, body.opt(key))
            merged.put("resumedFromJobId", sourceJobId)
            // A resumed job never merges by itself, as before.
            merged.put("allowAutoMerge", false)
            merged.optJSONObject("redLines")?.put("allowAutoMerge", false)
            return merged
        }
    }
}
