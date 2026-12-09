package blbl.cat3399.core.api

import blbl.cat3399.core.api.video.ArchiveRelatedPage
import blbl.cat3399.core.api.video.ArchiveRelatedRequest
import blbl.cat3399.core.api.video.HomeRecommendSourceResolver
import blbl.cat3399.core.api.video.UgcSeasonArchivesPage
import blbl.cat3399.core.api.video.UgcSeasonArchivesRequest
import blbl.cat3399.core.api.video.VideoApiSources
import blbl.cat3399.core.api.video.VideoCardPage
import blbl.cat3399.core.api.video.VideoCollectionSectionsPage
import blbl.cat3399.core.api.video.VideoCollectionSectionsRequest
import blbl.cat3399.core.api.video.VideoDetail
import blbl.cat3399.core.api.video.VideoDetailRequest
import blbl.cat3399.core.api.video.VideoDynamicTagRequest
import blbl.cat3399.core.api.video.VideoOnlineStatus
import blbl.cat3399.core.api.video.VideoOnlineStatusRequest
import blbl.cat3399.core.api.video.VideoPlayRequest
import blbl.cat3399.core.api.video.VideoPlayStream
import blbl.cat3399.core.api.video.VideoPlayerInfo
import blbl.cat3399.core.api.video.VideoPlayerInfoRequest
import blbl.cat3399.core.api.video.VideoPopularRequest
import blbl.cat3399.core.api.video.VideoRecommendPage
import blbl.cat3399.core.api.video.VideoRecommendRequest
import blbl.cat3399.core.api.video.VideoRegionRankRequest
import blbl.cat3399.core.api.video.VideoSeriesArchivesRequest
import blbl.cat3399.core.api.video.VideoShotInfo
import blbl.cat3399.core.api.video.VideoShotRequest
import blbl.cat3399.core.api.video.VideoSourceApi
import blbl.cat3399.core.api.video.VideoTagsPage
import blbl.cat3399.core.api.video.VideoTagsRequest
import blbl.cat3399.core.api.video.web.WebVideoApi
import blbl.cat3399.core.prefs.AppPrefs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeRecommendSourceTest {
    @Test
    fun normalizeHomeRecommendSource_falls_back_for_unknown_values() {
        assertEquals(AppPrefs.HOME_RCMD_FOLLOW_API, AppPrefs.normalizeHomeRecommendSource(null))
        assertEquals(AppPrefs.HOME_RCMD_FOLLOW_API, AppPrefs.normalizeHomeRecommendSource(""))
        assertEquals(AppPrefs.HOME_RCMD_FOLLOW_API, AppPrefs.normalizeHomeRecommendSource("unknown"))
        assertEquals(AppPrefs.HOME_RCMD_FOLLOW_API, AppPrefs.normalizeHomeRecommendSource("FOLLOW_API"))
        assertEquals(AppPrefs.HOME_RCMD_WEB, AppPrefs.normalizeHomeRecommendSource(" WEB "))
        assertEquals(AppPrefs.HOME_RCMD_APP, AppPrefs.normalizeHomeRecommendSource("App"))
        assertEquals(AppPrefs.HOME_RCMD_DESKTOP, AppPrefs.normalizeHomeRecommendSource("desktop"))
    }

    @Test
    fun resolveRequest_maps_all_four_modes() {
        val follow = HomeRecommendSourceResolver.resolveRequest(AppPrefs.HOME_RCMD_FOLLOW_API, freshIdx = 2, ps = 24, fetchRow = 25)
        assertNull(follow.sourceOverride)
        assertFalse(follow.webDesktopMode)
        assertEquals(24, follow.ps)

        val web = HomeRecommendSourceResolver.resolveRequest(AppPrefs.HOME_RCMD_WEB, freshIdx = 1, ps = 24, fetchRow = 1)
        assertEquals(BiliApiSource.WEB, web.sourceOverride)
        assertFalse(web.webDesktopMode)
        assertEquals(24, web.ps)

        val app = HomeRecommendSourceResolver.resolveRequest(AppPrefs.HOME_RCMD_APP, freshIdx = 1, ps = 24, fetchRow = 1)
        assertEquals(BiliApiSource.APP, app.sourceOverride)
        assertFalse(app.webDesktopMode)
        assertEquals(24, app.ps)

        val desktop = HomeRecommendSourceResolver.resolveRequest(AppPrefs.HOME_RCMD_DESKTOP, freshIdx = 1, ps = 24, fetchRow = 1)
        assertEquals(BiliApiSource.WEB, desktop.sourceOverride)
        assertTrue(desktop.webDesktopMode)
        assertEquals(30, desktop.ps)
    }

    @Test
    fun buildRecommendParams_switches_between_web_and_desktop_params() {
        val webParams =
            WebVideoApi.buildRecommendParams(
                VideoRecommendRequest(freshIdx = 1, ps = 24, fetchRow = 1, webDesktopMode = false),
            )
        assertEquals("V8", webParams["feed_version"])
        assertEquals("24", webParams["ps"])
        assertNull(webParams["plat"])

        val desktopFirstPage =
            WebVideoApi.buildRecommendParams(
                VideoRecommendRequest(freshIdx = 1, ps = 24, fetchRow = 1, webDesktopMode = true),
            )
        assertEquals("1", desktopFirstPage["plat"])
        assertEquals("V1", desktopFirstPage["feed_version"])
        assertEquals("0", desktopFirstPage["fresh_type"])
        assertEquals("5", desktopFirstPage["x_num"])
        assertEquals("4", desktopFirstPage["y_num"])
        assertEquals("30", desktopFirstPage["ps"])

        val desktopNextPage =
            WebVideoApi.buildRecommendParams(
                VideoRecommendRequest(freshIdx = 2, ps = 30, fetchRow = 31, webDesktopMode = true),
            )
        assertEquals("4", desktopNextPage["fresh_type"])
    }

    @Test
    fun recommend_downgrades_app_to_web_when_missing_app_auth_or_auth_error() =
        runBlocking {
            val recorded = mutableListOf<Pair<BiliApiSource, VideoRecommendRequest>>()
            val webApi =
                FakeVideoSourceApi(BiliApiSource.WEB) { req ->
                    recorded += BiliApiSource.WEB to req
                    VideoRecommendPage(source = BiliApiSource.WEB, request = req, items = emptyList())
                }
            val appApi =
                FakeVideoSourceApi(BiliApiSource.APP) { req ->
                    recorded += BiliApiSource.APP to req
                    throw BiliApiException(apiCode = -101, apiMessage = "not logged in")
                }

            val noAuthSources =
                VideoApiSources(
                    providers = listOf(webApi, appApi),
                    preferredSource = { BiliApiSource.WEB },
                    hasAppAuthSession = { false },
                )
            val page1 = noAuthSources.recommend(HomeRecommendSourceResolver.resolveRequest(AppPrefs.HOME_RCMD_APP))
            assertEquals(BiliApiSource.WEB, page1.source)
            assertEquals(1, recorded.size)
            assertEquals(BiliApiSource.WEB, recorded[0].first)

            recorded.clear()
            val expiredAuthSources =
                VideoApiSources(
                    providers = listOf(webApi, appApi),
                    preferredSource = { BiliApiSource.APP },
                    hasAppAuthSession = { true },
                )
            val page2 = expiredAuthSources.recommend(HomeRecommendSourceResolver.resolveRequest(AppPrefs.HOME_RCMD_APP))
            assertEquals(BiliApiSource.WEB, page2.source)
            assertEquals(listOf(BiliApiSource.APP, BiliApiSource.WEB), recorded.map { it.first })

            recorded.clear()
            val desktopPage =
                expiredAuthSources.recommend(HomeRecommendSourceResolver.resolveRequest(AppPrefs.HOME_RCMD_DESKTOP))
            assertEquals(BiliApiSource.WEB, desktopPage.source)
            assertTrue(recorded.single().second.webDesktopMode)
        }

    private class FakeVideoSourceApi(
        override val source: BiliApiSource,
        private val onRecommend: suspend (VideoRecommendRequest) -> VideoRecommendPage,
    ) : VideoSourceApi {
        override val capabilities: Set<BiliApiCapability> = setOf(BiliApiCapability.VIDEO_RECOMMEND)

        override suspend fun recommend(request: VideoRecommendRequest): VideoRecommendPage = onRecommend(request)

        override suspend fun detail(request: VideoDetailRequest): VideoDetail = error("unused")

        override suspend fun tags(request: VideoTagsRequest): VideoTagsPage = error("unused")

        override suspend fun popular(request: VideoPopularRequest): VideoCardPage<VideoPopularRequest> = error("unused")

        override suspend fun regionRank(request: VideoRegionRankRequest): VideoCardPage<VideoRegionRankRequest> = error("unused")

        override suspend fun dynamicTag(request: VideoDynamicTagRequest): VideoCardPage<VideoDynamicTagRequest> = error("unused")

        override suspend fun archiveRelated(request: ArchiveRelatedRequest): ArchiveRelatedPage = error("unused")

        override suspend fun playUrl(request: VideoPlayRequest): VideoPlayStream = error("unused")

        override suspend fun playerInfo(request: VideoPlayerInfoRequest): VideoPlayerInfo = error("unused")

        override suspend fun onlineStatus(request: VideoOnlineStatusRequest): VideoOnlineStatus = error("unused")

        override suspend fun videoShot(request: VideoShotRequest): VideoShotInfo = error("unused")

        override suspend fun ugcSeasonArchives(request: UgcSeasonArchivesRequest): UgcSeasonArchivesPage = error("unused")

        override suspend fun collectionSections(request: VideoCollectionSectionsRequest): VideoCollectionSectionsPage = error("unused")

        override suspend fun seriesArchives(request: VideoSeriesArchivesRequest): VideoCardPage<VideoSeriesArchivesRequest> = error("unused")
    }
}
