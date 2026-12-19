package com.suarez.coder

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.Settings
import com.suarez.coder.vps.VpsChatClient
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** P26b: `browserStealthEnabled` setting, its persistence, and its `browserStealth` field on `POST /v2/chat/sessions`. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BrowserStealthSettingTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        Settings.resetSharedCacheForTest()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
        Settings.resetSharedCacheForTest()
    }

    private fun settings() = Settings(ApplicationProvider.getApplicationContext())

    @Test
    fun browserStealthEnabledDefaultsToTrue() {
        assertTrue(settings().browserStealthEnabled)
    }

    @Test
    fun browserStealthEnabledToggleIsPersistedAcrossInstances() {
        settings().browserStealthEnabled = false
        assertFalse(settings().browserStealthEnabled)

        // A fresh cache reads the stored value from the backing preferences file, not from memory.
        Settings.resetSharedCacheForTest()
        assertFalse(settings().browserStealthEnabled)

        settings().browserStealthEnabled = true
        Settings.resetSharedCacheForTest()
        assertTrue(settings().browserStealthEnabled)
    }

    @Test
    fun createSessionPayloadCarriesSettingValue() {
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"session":{"id":"s1"}}"""))
        val s = settings()
        s.browserStealthEnabled = false
        val client =
            VpsChatClient(
                baseUrl = server.url("/").toString(),
                token = "tok",
                http = OkHttpClient(),
                browserStealthEnabled = { s.browserStealthEnabled },
            )

        runBlocking { client.createSession(title = "Deneme") }

        val body = JSONObject(server.takeRequest().body.readUtf8())
        assertFalse(body.getBoolean("browserStealth"))
    }

    @Test
    fun createSessionPayloadDefaultsToBrowserStealthTrue() {
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"session":{"id":"s2"}}"""))
        val s = settings()
        val client =
            VpsChatClient(
                baseUrl = server.url("/").toString(),
                token = "tok",
                http = OkHttpClient(),
                browserStealthEnabled = { s.browserStealthEnabled },
            )

        runBlocking { client.createSession() }

        assertEquals(true, JSONObject(server.takeRequest().body.readUtf8()).getBoolean("browserStealth"))
    }
}
