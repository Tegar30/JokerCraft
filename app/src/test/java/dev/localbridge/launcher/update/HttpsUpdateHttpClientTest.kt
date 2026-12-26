package dev.localbridge.launcher.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

class HttpsUpdateHttpClientTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeHttpURLConnection(
        url: URL,
        private val statusCode: Int,
        private val headers: Map<String, String> = emptyMap(),
        private val bodyBytes: ByteArray = ByteArray(0),
    ) : HttpURLConnection(url) {
        var disconnected = false

        override fun connect() {}
        override fun disconnect() {
            disconnected = true
        }

        override fun usingProxy(): Boolean = false
        override fun getResponseCode(): Int = statusCode
        override fun getHeaderField(name: String?): String? = headers[name]
        override fun getContentLengthLong(): Long = bodyBytes.size.toLong()
        override fun getInputStream(): InputStream = ByteArrayInputStream(bodyBytes)
    }

    @Test
    fun rejectsRedirectDowngradeToHttp() {
        val client = UpdateManager.HttpsUpdateHttpClient { url ->
            FakeHttpURLConnection(
                url = url,
                statusCode = 302,
                headers = mapOf("Location" to "http://insecure.example.com/manifest.json"),
            )
        }

        try {
            client.openHttpsWithRedirects("https://example.com/manifest.json", 1000, 1000)
            fail("Expected SecurityException for HTTP downgrade redirect")
        } catch (expected: SecurityException) {
            assertTrue(expected.message?.contains("non-HTTPS") == true)
        }
    }

    @Test
    fun rejectsMoreThanSixRedirects() {
        var hop = 0
        val client = UpdateManager.HttpsUpdateHttpClient { url ->
            hop++
            FakeHttpURLConnection(
                url = url,
                statusCode = 302,
                headers = mapOf("Location" to "https://example.com/hop/$hop"),
            )
        }

        try {
            client.openHttpsWithRedirects("https://example.com/start", 1000, 1000)
            fail("Expected IllegalStateException when exceeding max redirects")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message?.contains("Too many redirects") == true)
        }
    }

    @Test
    fun rejectsRedirectWithoutLocationHeader() {
        val client = UpdateManager.HttpsUpdateHttpClient { url ->
            FakeHttpURLConnection(url = url, statusCode = 301)
        }

        try {
            client.openHttpsWithRedirects("https://example.com/start", 1000, 1000)
            fail("Expected IllegalStateException when Location header is missing")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message?.contains("Location") == true)
        }
    }

    @Test
    fun handlesHttpErrorsAndValidHttpsRedirect() {
        val errorClient = UpdateManager.HttpsUpdateHttpClient { url ->
            FakeHttpURLConnection(url = url, statusCode = 404)
        }
        try {
            errorClient.fetchText("https://example.com/missing.json", 1000, 1000)
            fail("Expected IllegalStateException on HTTP 404")
        } catch (expected: IllegalStateException) {
            assertEquals("HTTP 404", expected.message)
        }

        val downloadTarget = File(tempFolder.root, "payload.zip")
        try {
            errorClient.downloadToFile("https://example.com/missing.zip", downloadTarget, 1000, 1000, AtomicBoolean(false)) { _, _ -> }
            fail("Expected IllegalStateException on HTTP 404 download")
        } catch (expected: IllegalStateException) {
            assertEquals("HTTP 404", expected.message)
        }

        val redirectClient = UpdateManager.HttpsUpdateHttpClient { url ->
            if (url.path == "/latest") {
                FakeHttpURLConnection(
                    url = url,
                    statusCode = 302,
                    headers = mapOf("Location" to "/v0.5.4/manifest.json"),
                )
            } else {
                FakeHttpURLConnection(
                    url = url,
                    statusCode = 200,
                    bodyBytes = """{"app_version":"0.5.4"}""".toByteArray(Charsets.UTF_8),
                )
            }
        }
        assertEquals(
            """{"app_version":"0.5.4"}""",
            redirectClient.fetchText("https://example.com/latest", 1000, 1000),
        )
    }
}
