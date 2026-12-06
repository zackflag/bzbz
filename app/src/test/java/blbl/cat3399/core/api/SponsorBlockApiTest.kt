package blbl.cat3399.core.api

import blbl.cat3399.core.net.BiliClient
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SponsorBlockApiTest {
    @Test
    fun querySkipSegmentsWithFallback_should_retry_fallback_on_network_error() =
        runBlocking {
            val requestedUrls = mutableListOf<String>()
            val result =
                SponsorBlockApi.querySkipSegmentsWithFallback(
                    primaryBaseUrl = "https://bsbsb.top",
                    fallbackBaseUrl = "http://154.222.28.109",
                    bvid = "BV1xx411c7mD",
                    cid = 12345L,
                    forceRefresh = false,
                    parseSegments = {
                        listOf(
                            SponsorBlockApi.Segment(
                                cid = 12345L,
                                startMs = 10_000L,
                                endMs = 25_000L,
                                category = "sponsor",
                                uuid = "u1",
                                actionType = "skip",
                            ),
                        )
                    },
                ) { url, _ ->
                    requestedUrls.add(url)
                    if (url.startsWith("https://bsbsb.top")) {
                        throw IOException("dns failure")
                    }
                    BiliClient.StringResponse(
                        code = 200,
                        message = "OK",
                        body = "ok",
                    )
                }

            assertEquals(2, requestedUrls.size)
            assertTrue(requestedUrls[0].startsWith("https://bsbsb.top/api/skipSegments"))
            assertTrue(requestedUrls[1].startsWith("http://154.222.28.109/api/skipSegments"))
            assertEquals(SponsorBlockApi.FetchState.SUCCESS, result.state)
            assertEquals(1, result.segments.size)
            assertTrue(result.detail.orEmpty().contains("retry_fallback"))
        }

    @Test
    fun querySkipSegmentsWithFallback_should_not_retry_fallback_on_404() =
        runBlocking {
            val requestedUrls = mutableListOf<String>()
            val result =
                SponsorBlockApi.querySkipSegmentsWithFallback(
                    primaryBaseUrl = "https://bsbsb.top",
                    fallbackBaseUrl = "http://154.222.28.109",
                    bvid = "BV1xx411c7mD",
                    cid = 12345L,
                    forceRefresh = false,
                ) { url, _ ->
                    requestedUrls.add(url)
                    BiliClient.StringResponse(
                        code = 404,
                        message = "Not Found",
                        body = "",
                    )
                }

            assertEquals(1, requestedUrls.size)
            assertEquals(SponsorBlockApi.FetchState.NOT_FOUND, result.state)
        }
}
