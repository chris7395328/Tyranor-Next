package com.tyranor.next.core.engine.krkrwgpu3

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KrkrWgpu3KernelManagerTest {
    private fun release(
        tag: String,
        asset: String = "libkrkrwgpu3.so",
        digest: String? = "sha256:" + "A".repeat(64),
        url: String = "https://example.test/$tag/lib.so",
        publishedAt: String = "2026-12-25T00:00:00Z",
        draft: Boolean = false,
        prerelease: Boolean = false,
    ): String {
        val digestField = if (digest == null) "null" else "\"$digest\""
        return """
            {
              "tag_name": "$tag",
              "published_at": "$publishedAt",
              "draft": $draft,
              "prerelease": $prerelease,
              "assets": [
                {
                  "name": "$asset",
                  "digest": $digestField,
                  "browser_download_url": "$url",
                  "size": 123
                }
              ]
            }
        """.trimIndent()
    }

    @Test
    fun keepsLatestThreeCompatibleReleasesInOrder() {
        val raw = listOf(
            release("native-arm64-aaaaaaa-12"),
            release("native-arm64-bbbbbbb-11"),
            release("native-arm64-ccccccc-10", asset = "libkrkrsdl3.so"),
            release("native-arm64-ddddddd-9"),
            release("native-arm64-eeeeeee-8"),
        ).joinToString(",", "[", "]")

        val releases = KrkrWgpu3KernelManager.parseKernelReleases(raw)

        assertEquals(
            listOf(
                "native-arm64-aaaaaaa-12",
                "native-arm64-bbbbbbb-11",
                "native-arm64-ddddddd-9",
            ),
            releases.map { it.tag },
        )
        assertEquals("a".repeat(64), releases.first().sha256)
        assertEquals(123L, releases.first().sizeBytes)
    }

    @Test
    fun skipsDraftsPrereleasesAndReleasesWithoutUsableDigestOrHttpsAsset() {
        val raw = listOf(
            release("native-arm64-aaaaaaa-12", draft = true),
            release("native-arm64-bbbbbbb-11", prerelease = true),
            release("native-arm64-ccccccc-10", digest = null),
            release("native-arm64-ddddddd-9", url = "http://example.test/lib.so"),
            release("not-a-kernel-tag"),
            release("native-arm64-eeeeeee-8"),
        ).joinToString(",", "[", "]")

        val releases = KrkrWgpu3KernelManager.parseKernelReleases(raw)

        assertEquals(listOf("native-arm64-eeeeeee-8"), releases.map { it.tag })
    }

    @Test
    fun returnsEmptyWhenNothingMatches() {
        val raw = "[" + release("native-arm64-ccccccc-10", asset = "libkrkrsdl3.so") + "]"

        assertTrue(KrkrWgpu3KernelManager.parseKernelReleases(raw).isEmpty())
    }

    @Test
    fun reportsUpdateWhenCurrentDigestDiffersFromLatestRelease() {
        val latest = KrkrWgpu3KernelRelease(
            tag = "native-arm64-bbbbbbb-12",
            sha256 = "b".repeat(64),
            downloadUrl = "https://example.test/lib.so",
            sizeBytes = 123,
        )
        val current = KrkrWgpu3KernelState("native-arm64-aaaaaaa-11", "a".repeat(64))

        val update = KrkrWgpu3KernelManager.updateFrom(current, latest)

        assertEquals(current, update?.current)
        assertEquals(latest.tag, update?.latestVersion)
    }

    @Test
    fun skipsUpdateWhenDigestMatchesOrCurrentDigestIsUnknown() {
        val latest = KrkrWgpu3KernelRelease(
            tag = "native-arm64-bbbbbbb-12",
            sha256 = "b".repeat(64),
            downloadUrl = "https://example.test/lib.so",
            sizeBytes = 123,
        )
        val current = KrkrWgpu3KernelState("native-arm64-bbbbbbb-12", "B".repeat(64))

        assertEquals(null, KrkrWgpu3KernelManager.updateFrom(current, latest))
        assertEquals(null, KrkrWgpu3KernelManager.updateFrom(current.copy(sha256 = null), latest))
        assertEquals(null, KrkrWgpu3KernelManager.updateFrom(current.copy(sha256 = ""), latest))
    }

    @Test
    fun ordersCompatibleKernelsByPublicationTimeBeforeTakingThree() {
        val raw = listOf(13, 15, 14, 16).joinToString(",", "[", "]") { build ->
            release("native-arm64-aaaaaaa-$build", publishedAt = "2026-12-25T${build}:00:00Z")
        }

        val releases = KrkrWgpu3KernelManager.parseKernelReleases(raw)

        assertEquals(listOf("16", "15", "14"), releases.map { it.tag.substringAfterLast('-') })
    }

    private fun success(build: Int) = KrkrWgpu3ReleasesResult.Success(
        KrkrWgpu3KernelManager.parseKernelReleases(
            "[" + release("native-arm64-aaaaaaa-$build", digest = "sha256:" + build.toString().repeat(64)) + "]",
        ),
    )

    @Test
    fun manualRetryReplacesFailedPanelCheckAndEarlierReleaseImmediately() = runBlocking {
        var now = 0L
        val first = success(1)
        val next = success(2)
        val failure = KrkrWgpu3ReleasesResult.Failed(KrkrWgpu3KernelError.NETWORK)
        val responses = ArrayDeque(listOf(first, failure, next))
        val cache = KrkrWgpu3KernelManager.ReleaseCache({ now }) { responses.removeFirst() }

        assertEquals(first, cache.load())
        now = 30 * 60_000L
        assertEquals(failure, cache.load())
        now += 5_000L
        assertEquals(failure, cache.load())
        assertEquals(next, cache.load(retryFailure = true))
        val latest = (cache.load() as KrkrWgpu3ReleasesResult.Success).releases.single()
        val installed = next.releases.single()
        val current = KrkrWgpu3KernelState(installed.tag, installed.sha256)
        assertEquals(null, KrkrWgpu3KernelManager.updateFrom(current, latest))
    }

    @Test
    fun automaticChecksRespectFailureAndSuccessExpiryFromRequestCompletion() = runBlocking {
        var now = 0L
        val failure = KrkrWgpu3ReleasesResult.Failed(KrkrWgpu3KernelError.NO_RELEASES)
        val first = success(1)
        val next = success(2)
        val responses = ArrayDeque(listOf(failure, first, next))
        val cache = KrkrWgpu3KernelManager.ReleaseCache({ now }) {
            now += 2_000L
            responses.removeFirst()
        }

        assertEquals(failure, cache.load())
        now += 59_999L
        assertEquals(failure, cache.load())
        now++
        assertEquals(first, cache.load())
        now += 30 * 60_000L - 1
        assertEquals(first, cache.load(retryFailure = true))
        now++
        assertEquals(next, cache.load())
    }

    @Test
    fun overlappingPanelAndKernelPageShareOneRequest() = runBlocking {
        val response = CompletableDeferred<KrkrWgpu3ReleasesResult>()
        var requests = 0
        val cache = KrkrWgpu3KernelManager.ReleaseCache({ 0L }) {
            requests++
            response.await()
        }
        val panel = async(start = CoroutineStart.UNDISPATCHED) { cache.load() }
        val page = async(start = CoroutineStart.UNDISPATCHED) { cache.load(retryFailure = true) }
        val published = success(1)
        response.complete(published)

        assertEquals(published, panel.await())
        assertEquals(published, page.await())
        assertEquals(1, requests)
    }

    @Test
    fun usesPrimaryForkReleasesWithoutCallingUpstreamFallback() {
        val requested = mutableListOf<String>()
        val result = KrkrWgpu3KernelManager.fetchReleasesFromSources(
            fetchJson = { url ->
                requested += url
                when (url) {
                    KrkrWgpu3KernelManager.PRIMARY_RELEASES_API ->
                        "[" + release("native-arm64-aaaaaaa-12") + "]"
                    else -> error("unexpected fallback request: $url")
                }
            },
        )

        assertEquals(listOf(KrkrWgpu3KernelManager.PRIMARY_RELEASES_API), requested)
        val success = result as KrkrWgpu3ReleasesResult.Success
        assertEquals(listOf("native-arm64-aaaaaaa-12"), success.releases.map { it.tag })
    }

    @Test
    fun fallsBackToUpstreamWhenPrimaryForkHasNoFormalReleases() {
        val requested = mutableListOf<String>()
        val result = KrkrWgpu3KernelManager.fetchReleasesFromSources(
            fetchJson = { url ->
                requested += url
                when (url) {
                    KrkrWgpu3KernelManager.PRIMARY_RELEASES_API -> "[" +
                        release("native-arm64-ddddddd-1", draft = true) + "," +
                        release("native-arm64-eeeeeee-2", prerelease = true) + "]"
                    KrkrWgpu3KernelManager.FALLBACK_RELEASES_API ->
                        "[" + release("native-arm64-bbbbbbb-16") + "]"
                    else -> error("unexpected url: $url")
                }
            },
        )

        assertEquals(
            listOf(
                KrkrWgpu3KernelManager.PRIMARY_RELEASES_API,
                KrkrWgpu3KernelManager.FALLBACK_RELEASES_API,
            ),
            requested,
        )
        val success = result as KrkrWgpu3ReleasesResult.Success
        assertEquals(listOf("native-arm64-bbbbbbb-16"), success.releases.map { it.tag })
    }

    @Test
    fun fallsBackToUpstreamWhenPrimaryForkReturnsEmptyList() {
        val requested = mutableListOf<String>()
        val result = KrkrWgpu3KernelManager.fetchReleasesFromSources(
            fetchJson = { url ->
                requested += url
                when (url) {
                    KrkrWgpu3KernelManager.PRIMARY_RELEASES_API -> "[]"
                    KrkrWgpu3KernelManager.FALLBACK_RELEASES_API ->
                        "[" + release("native-arm64-ccccccc-15") + "]"
                    else -> error("unexpected url: $url")
                }
            },
        )

        assertEquals(
            listOf(
                KrkrWgpu3KernelManager.PRIMARY_RELEASES_API,
                KrkrWgpu3KernelManager.FALLBACK_RELEASES_API,
            ),
            requested,
        )
        val success = result as KrkrWgpu3ReleasesResult.Success
        assertEquals(listOf("native-arm64-ccccccc-15"), success.releases.map { it.tag })
    }

    @Test
    fun failsClosedWhenPrimaryForkHasNonMatchingFormalRelease() {
        val requested = mutableListOf<String>()
        val result = KrkrWgpu3KernelManager.fetchReleasesFromSources(
            fetchJson = { url ->
                requested += url
                "[" + release("v1.0.0") + "]"
            },
        )

        assertEquals(listOf(KrkrWgpu3KernelManager.PRIMARY_RELEASES_API), requested)
        assertEquals(KrkrWgpu3ReleasesResult.Failed(KrkrWgpu3KernelError.NO_RELEASES), result)
    }

    @Test
    fun failsClosedWhenPrimaryForkNetworkCallFails() {
        val requestedNull = mutableListOf<String>()
        val nullResult = KrkrWgpu3KernelManager.fetchReleasesFromSources(
            fetchJson = { url ->
                requestedNull += url
                null
            },
        )
        assertEquals(listOf(KrkrWgpu3KernelManager.PRIMARY_RELEASES_API), requestedNull)
        assertEquals(KrkrWgpu3ReleasesResult.Failed(KrkrWgpu3KernelError.NETWORK), nullResult)

        val requestedError = mutableListOf<String>()
        var capturedError: Throwable? = null
        val errorResult = KrkrWgpu3KernelManager.fetchReleasesFromSources(
            fetchJson = { url ->
                requestedError += url
                throw IOException("boom")
            },
            onNetworkError = { capturedError = it },
        )
        assertEquals(listOf(KrkrWgpu3KernelManager.PRIMARY_RELEASES_API), requestedError)
        assertEquals(KrkrWgpu3ReleasesResult.Failed(KrkrWgpu3KernelError.NETWORK), errorResult)
        assertTrue(capturedError is IOException)
    }

    @Test
    fun failsClosedOnMalformedPrimaryJsonAndBothEmptySources() {
        val requestedMalformed = mutableListOf<String>()
        var capturedParseError: Throwable? = null
        val malformedResult = KrkrWgpu3KernelManager.fetchReleasesFromSources(
            fetchJson = { url ->
                requestedMalformed += url
                "{not-an-array}"
            },
            onParseError = { capturedParseError = it },
        )
        assertEquals(listOf(KrkrWgpu3KernelManager.PRIMARY_RELEASES_API), requestedMalformed)
        assertEquals(KrkrWgpu3ReleasesResult.Failed(KrkrWgpu3KernelError.NETWORK), malformedResult)
        assertTrue(capturedParseError != null)

        val requestedEmpty = mutableListOf<String>()
        val emptyResult = KrkrWgpu3KernelManager.fetchReleasesFromSources(
            fetchJson = { url ->
                requestedEmpty += url
                "[]"
            },
        )
        assertEquals(
            listOf(
                KrkrWgpu3KernelManager.PRIMARY_RELEASES_API,
                KrkrWgpu3KernelManager.FALLBACK_RELEASES_API,
            ),
            requestedEmpty,
        )
        assertEquals(KrkrWgpu3ReleasesResult.Failed(KrkrWgpu3KernelError.NO_RELEASES), emptyResult)
    }

    @Test(expected = CancellationException::class)
    fun rethrowsCancellationWithoutFallingBackOrReportingError() {
        var reportedError = false
        KrkrWgpu3KernelManager.fetchReleasesFromSources(
            fetchJson = { url ->
                if (url == KrkrWgpu3KernelManager.PRIMARY_RELEASES_API) {
                    throw CancellationException("cancelled")
                }
                error("unexpected fallback: $url")
            },
            onNetworkError = { reportedError = true },
            onParseError = { reportedError = true },
        )
        assertTrue(!reportedError)
    }
}
