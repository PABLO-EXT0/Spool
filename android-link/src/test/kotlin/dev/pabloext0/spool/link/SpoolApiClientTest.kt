package dev.pabloext0.spool.link

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpoolApiClientTest {
    private val client = SpoolApiClient(
        host = "192.168.1.10",
        port = 7453,
        client = OkHttpClient(),
        bearerToken = "test-token",
    )

    @Test
    fun remuxUrlOmitsStartMsWhenZeroOrNegative() {
        val defaultUrl = client.remuxUrl("vid-1")
        assertTrue(defaultUrl.endsWith("/v1/videos/vid-1/remux"))
        assertFalse(defaultUrl.contains("start_ms"))

        val zeroUrl = client.remuxUrl("vid-1", 0L)
        assertEquals(defaultUrl, zeroUrl)

        val negativeUrl = client.remuxUrl("vid-1", -500L)
        assertEquals(defaultUrl, negativeUrl)
    }

    @Test
    fun remuxUrlIncludesStartMsQueryParameterWhenPositive() {
        val seekUrl = client.remuxUrl("vid-1", 42_500L)
        assertTrue(seekUrl.endsWith("/v1/videos/vid-1/remux?start_ms=42500"))
    }
}
