package com.suarez.coder.vps

import com.suarez.coder.vps.core.PictureFile
import com.suarez.coder.vps.core.pictureOf
import com.suarez.coder.vps.llm.Picture
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

class JobPicturesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun png(
        width: Int = 40,
        height: Int = 20,
    ) = Picture("image/png", Base64.getEncoder().encodeToString(pictureOf(width, height)))

    @Test
    fun picturesAreNumberedPerJobAndSmallEnoughForAPhone() {
        val pictures = JobPictures(folder.root)
        assertEquals(1, pictures.keep("job-1", png(2_560, 1_440)))
        assertEquals(2, pictures.keep("job-1", png()))
        assertEquals(1, pictures.keep("job-2", png()))

        val shot = pictures.read("job-1", 1)!!
        assertEquals("image/jpeg", PictureFile.typeOf(shot))
        assertEquals(1_280 to 720, PictureFile.sizeOf(shot))
        assertNull(pictures.read("job-1", 3))
        assertNull(pictures.read("job-3", 1))
    }

    @Test
    fun aPictureThatCannotBeOpenedIsNotKept() {
        val pictures = JobPictures(folder.root)
        assertNull(pictures.keep("job-1", Picture("image/png", Base64.getEncoder().encodeToString("nothing".toByteArray()))))
        assertNull(pictures.read("job-1", 1))
    }

    @Test
    fun neitherALongJobNorManyJobsFillTheDisk() {
        val pictures = JobPictures(folder.root, maxJobs = 2, maxPerJob = 2)
        assertEquals(listOf(1, 2, 3, 4), (1..4).map { pictures.keep("job-1", png()) })
        assertEquals("the newest ones show the result", listOf("3", "4"), File(folder.root, "job-1").list()!!.sorted())
        File(folder.root, "job-1").setLastModified(1_000)
        pictures.keep("job-2", png())
        pictures.keep("job-3", png())
        assertEquals("the oldest job lost its pictures", listOf("job-2", "job-3"), folder.root.list()!!.sorted())
    }

    @Test
    fun clientsFetchAPictureByItsNumber() {
        val engine =
            object : VpsJobEngine {
                override suspend fun run(ctx: VpsJobContext) {}
            }
        val server = VpsHttpServer(requestedPort = 0, host = "127.0.0.1", token = "sekret", engine = engine, envProvider = { null }, jobStoreDir = folder.newFolder("jobs"), toolWorkspacesRoot = folder.newFolder("tools"))
        server.start()
        try {
            server.registry.pictures!!.keep("job-1", png())

            fun <T> get(
                path: String,
                token: String = "sekret",
                read: (Response) -> T,
            ): T = OkHttpClient().newCall(Request.Builder().url("http://127.0.0.1:${server.port}$path").header("Authorization", "Bearer $token").build()).execute().use(read)

            val (type, bytes) = get("/v2/jobs/job-1/pictures/1") { it.header("Content-Type") to it.body!!.bytes() }
            assertEquals("image/jpeg", type)
            assertEquals(40 to 20, PictureFile.sizeOf(bytes))
            assertEquals(404, get("/v2/jobs/job-1/pictures/2") { it.code })
            assertEquals(404, get("/v2/jobs/..%2Fjob-1/pictures/1") { it.code })
            assertTrue(get("/v2/jobs/job-1/pictures/1", token = "wrong") { it.code } == 401)
        } finally {
            server.stop()
        }
    }
}
