package com.suarez.coder.vps

import com.suarez.coder.vps.core.PictureFile
import com.suarez.coder.vps.llm.Picture
import java.io.File

/**
 * What the workers looked at, for clients that show it in the chat. The pictures lie beside the history of the jobs and are
 * fetched one by one, so the events stay small. Only the newest jobs keep theirs, and only the newest pictures of a job.
 */
internal class JobPictures(
    private val dir: File,
    private val maxJobs: Int = 100,
    private val maxPerJob: Int = 30,
) {
    /** Keeps a small copy of [picture] and returns its number in the job, or null when it is not kept. */
    fun keep(
        jobId: String,
        picture: Picture,
    ): Int? {
        val bytes = PictureFile.preview(picture) ?: return null
        return synchronized(this) {
            val own = folderOf(jobId)
            if (!own.isDirectory) {
                makeRoom()
                own.mkdirs()
            }
            val number = (own.list().orEmpty().mapNotNull { it.toIntOrNull() }.maxOrNull() ?: 0) + 1
            File(own, "$number").writeBytes(bytes)
            File(own, "${number - maxPerJob}").delete()
            number
        }
    }

    fun read(
        jobId: String,
        number: Int,
    ): ByteArray? = File(folderOf(jobId), "$number").takeIf { it.isFile }?.readBytes()

    private fun folderOf(jobId: String) = File(dir, VpsJobEventStore.sanitizeJobId(jobId))

    private fun makeRoom() {
        val jobs = dir.listFiles { f -> f.isDirectory }.orEmpty().sortedBy { it.lastModified() }
        jobs.take((jobs.size - maxJobs + 1).coerceAtLeast(0)).forEach { it.deleteRecursively() }
    }
}
