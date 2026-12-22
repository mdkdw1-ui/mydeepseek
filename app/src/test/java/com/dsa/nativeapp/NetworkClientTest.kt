package com.dsa.nativeapp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Timeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * OkHttp 통합 계층(NetworkClient)의 순수 정책·토큰 마스킹·응답/오류/취소 매핑 테스트.
 * 실제 네트워크 없이(가짜 Call) 오프라인에서 100% 통과하도록 구성합니다.
 */
class NetworkClientTest {

    // GitHub 푸시 보호 오탐을 피하려고 토큰 모양 문자열은 조각을 이어 붙여 만듭니다.
    private val fakeToken = "ghp_" + "test".repeat(8) + "1234"

    // ----- HttpPolicy: 재시도·5xx·성공 판정 -----

    @Test
    fun transient5xxStatusesAreRetryable() {
        assertTrue(HttpPolicy.isTransientStatus(500))
        assertTrue(HttpPolicy.isTransientStatus(502))
        assertTrue(HttpPolicy.isTransientStatus(503))
        assertTrue(HttpPolicy.isTransientStatus(504))
        assertFalse(HttpPolicy.isTransientStatus(404))
        assertFalse(HttpPolicy.isTransientStatus(401))
        assertFalse(HttpPolicy.isTransientStatus(422))
        assertFalse(HttpPolicy.isTransientStatus(200))
        assertFalse(HttpPolicy.isTransientStatus(429))
    }

    @Test
    fun onlyIdempotentMethodsAreRetriedWithinLimit() {
        assertTrue(HttpPolicy.isIdempotent("GET"))
        assertTrue(HttpPolicy.isIdempotent("head"))
        assertFalse(HttpPolicy.isIdempotent("POST"))
        assertFalse(HttpPolicy.isIdempotent("PUT"))
        assertFalse(HttpPolicy.isIdempotent("PATCH"))

        assertTrue(HttpPolicy.canRetry("GET", attempt = 0, maxRetries = 2))
        assertTrue(HttpPolicy.canRetry("GET", attempt = 1, maxRetries = 2))
        assertFalse(HttpPolicy.canRetry("GET", attempt = 2, maxRetries = 2))
        assertFalse(HttpPolicy.canRetry("POST", attempt = 0, maxRetries = 2))
        assertFalse(HttpPolicy.canRetry("PUT", attempt = 0, maxRetries = 2))
        assertFalse(HttpPolicy.canRetry("PATCH", attempt = 0, maxRetries = 2))
    }

    @Test
    fun backoffGrowsExponentiallyAndCaps() {
        assertEquals(300L, HttpPolicy.backoffMillis(0))
        assertEquals(600L, HttpPolicy.backoffMillis(1))
        assertEquals(1200L, HttpPolicy.backoffMillis(2))
        assertEquals(2000L, HttpPolicy.backoffMillis(3))
        assertEquals(2000L, HttpPolicy.backoffMillis(10))
        assertEquals(300L, HttpPolicy.backoffMillis(-1))
    }

    @Test
    fun successRangeIs2xxOnly() {
        assertTrue(HttpPolicy.isSuccess(200))
        assertTrue(HttpPolicy.isSuccess(201))
        assertTrue(HttpPolicy.isSuccess(204))
        assertFalse(HttpPolicy.isSuccess(199))
        assertFalse(HttpPolicy.isSuccess(301))
        assertFalse(HttpPolicy.isSuccess(404))
    }

    // ----- TokenMasker: 안전 로깅/토큰 마스킹 -----

    @Test
    fun maskTokenNeverRevealsValue() {
        assertEquals("***", TokenMasker.maskToken(fakeToken))
        assertEquals("(없음)", TokenMasker.maskToken(""))
        assertEquals("(없음)", TokenMasker.maskToken("   "))
    }

    @Test
    fun sanitizeRemovesExactTokenAndAuthHeaders() {
        val masked = TokenMasker.sanitize("Authorization: Bearer $fakeToken", fakeToken)
        assertFalse(masked.contains(fakeToken))
        assertTrue(masked.contains("Bearer ***"))
        assertTrue(masked.contains("Authorization"))

        val header = TokenMasker.sanitize("Basic dXNlcjpwYXNz")
        assertFalse(header.contains("dXNlcjpwYXNz"))
        assertTrue(header.contains("Basic ***"))
    }

    @Test
    fun sanitizeRemovesKnownGitHubTokenPatterns() {
        val classic = "ghp_" + "A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6Q7r8"
        val fineGrained = "github_pat_" + "11ABCDEFG0123456789_abcdefghijklmnop"
        assertEquals("토큰 ***", TokenMasker.sanitize("토큰 $classic"))
        assertEquals("토큰 ***", TokenMasker.sanitize("토큰 $fineGrained"))
        assertFalse(TokenMasker.sanitize(classic).contains("A1b2C3d4"))
    }

    @Test
    fun sanitizeMasksGitCredentialAndQuerySecrets() {
        val url = "https://x-access-token:$fakeToken@github.com/mdkdw1-ui/mydeepseek.git"
        val maskedUrl = TokenMasker.sanitize(url, fakeToken)
        assertFalse(maskedUrl.contains(fakeToken))
        assertTrue(maskedUrl.contains("x-access-token:***"))
        assertTrue(maskedUrl.contains("github.com/mdkdw1-ui/mydeepseek.git"))

        val query = TokenMasker.sanitize(
            "https://api.github.com/repos/a/b?access_token=hidden123&ref=main",
            fakeToken
        )
        assertFalse(query.contains("hidden123"))
        assertTrue(query.contains("access_token=***"))
        assertTrue(query.contains("ref=main"))
    }

    @Test
    fun sensitiveHeadersAreMaskedAndNormalHeadersKept() {
        assertEquals("***", TokenMasker.maskHeader("Authorization", "Bearer $fakeToken"))
        assertEquals("***", TokenMasker.maskHeader("cookie", "sid=abc"))
        assertEquals("***", TokenMasker.maskHeader("X-API-Key", "k"))
        assertEquals(
            "application/vnd.github+json",
            TokenMasker.maskHeader("Accept", "application/vnd.github+json")
        )
        assertEquals(
            "DSA-Native",
            TokenMasker.maskHeader("User-Agent", "DSA-Native")
        )
    }

    @Test
    fun safeLogFormatMasksUrlAndDescribesFailures() {
        val line = SafeLoggingInterceptor.formatResponse(
            "GET",
            "https://api.github.com/repos/o/r?access_token=abc123secret&ref=main",
            200,
            42L
        )
        assertTrue(line.startsWith("HTTP 200 · GET "))
        assertTrue(line.contains("access_token=***"))
        assertTrue(line.contains("ref=main"))
        assertTrue(line.endsWith("· 42ms"))
        assertFalse(line.contains("abc123secret"))

        val failure = SafeLoggingInterceptor.formatFailure(
            "PUT",
            "https://api.github.com/repos/o/r/contents/a.kt",
            IOException("connection reset")
        )
        assertTrue(failure.contains("HTTP 실패"))
        assertTrue(failure.contains("PUT"))
        assertTrue(failure.contains("네트워크 오류: connection reset"))
    }

    // ----- GitHubErrors: 네트워크 오류 매핑 & 취소 재전파 -----

    @Test
    fun networkErrorsMapToReadableMessages() {
        assertTrue(
            GitHubErrors.describe(SocketTimeoutException("timeout"))
                .contains("네트워크 시간 초과")
        )
        assertTrue(
            GitHubErrors.describe(UnknownHostException("api.github.com"))
                .contains("호스트를 찾을 수 없음")
        )
        assertEquals(
            "네트워크 오류: connection reset",
            GitHubErrors.describe(IOException("connection reset"))
        )
        assertEquals("boom", GitHubErrors.describe(IllegalStateException("boom")))
    }

    @Test
    fun cancellationExceptionIsAlwaysRethrown() {
        try {
            GitHubErrors.describe(CancellationException("cancelled"))
            fail("CancellationException이 전파되어야 합니다")
        } catch (e: CancellationException) {
            assertEquals("cancelled", e.message)
        }
    }

    @Test
    fun httpFailureTruncatesLongErrorBody() {
        val longBody = "x".repeat(1000)
        val message = GitHubErrors.httpFailure(502, longBody)
        assertEquals("HTTP 502: " + "x".repeat(300), message)

        val custom = GitHubErrors.httpFailure(422, "abc", maxChars = 2)
        assertEquals("HTTP 422: ab", custom)
    }

    // ----- NetworkClient: 싱글톤 설정 -----

    @Test
    fun singletonClientSharesPoolTimeoutsAndSafetyInterceptor() {
        assertSame(NetworkClient.client, NetworkClient.client)
        assertSame(NetworkClient.downloadClient, NetworkClient.downloadClient)

        val client = NetworkClient.client
        assertEquals(15_000, client.connectTimeoutMillis)
        assertEquals(30_000, client.readTimeoutMillis)
        assertEquals(30_000, client.writeTimeoutMillis)
        assertFalse(client.followRedirects)
        assertTrue(client.retryOnConnectionFailure)
        assertTrue(client.interceptors.any { it is SafeLoggingInterceptor })

        val download = NetworkClient.downloadClient
        assertSame(client.connectionPool, download.connectionPool)
        assertEquals(120_000, download.readTimeoutMillis)
        assertEquals(15_000, download.connectTimeoutMillis)
        assertTrue(download.followRedirects)
        assertTrue(download.interceptors.any { it is SafeLoggingInterceptor })
    }

    // ----- Call.awaitResponse: 응답·오류·취소 매핑 -----

    @Test
    fun awaitResponseReturnsSuccessfulResponse() = runBlocking {
        val call = FakeCall()
        call.respond(200, "{\"login\":\"mdkdw1-ui\"}")
        val response = call.awaitResponse()
        response.use {
            assertEquals(200, it.code)
            assertEquals("{\"login\":\"mdkdw1-ui\"}", it.body?.string())
        }
    }

    @Test
    fun awaitResponseFailsWithIOException() = runBlocking {
        val call = FakeCall { it.fail(IOException("offline")) }
        try {
            call.awaitResponse()
            fail("IOException이 전파되어야 합니다")
        } catch (e: IOException) {
            assertEquals("offline", e.message)
        }
    }

    @Test
    fun cancellingCoroutineCancelsInFlightCallAndRethrowsCancellation() = runBlocking {
        val call = FakeCall() // 응답도 실패도 보내지 않고 대기시킵니다.
        val job = launch { call.awaitResponse() }
        while (!call.enqueued) yield()
        job.cancelAndJoin()
        assertTrue(call.canceled)
        assertTrue(job.isCancelled)
    }

    // ----- executeWithRetry: 일시적 5xx/IO 재시도와 비멱등 보호 -----

    @Test
    fun getRetriesTransient503ThenSucceeds() = runBlocking {
        val codes = ArrayDeque(listOf(503, 200))
        var attempts = 0
        val response = executeWithRetry("GET", maxRetries = 2, backoff = { 0L }) {
            attempts++
            FakeCall().also { it.respond(codes.removeFirst(), "ok") }
        }
        response.use {
            assertEquals(200, it.code)
            assertEquals("ok", it.body?.string())
        }
        assertEquals(2, attempts)
    }

    @Test
    fun getRetriesIOExceptionThenSucceeds() = runBlocking {
        var attempts = 0
        val response = executeWithRetry("GET", maxRetries = 2, backoff = { 0L }) {
            attempts++
            val call = FakeCall()
            if (attempts == 1) call.fail(IOException("connection reset"))
            else call.respond(200, "ok")
            call
        }
        response.use { assertEquals(200, it.code) }
        assertEquals(2, attempts)
    }

    @Test
    fun getGivesUpAfterMaxRetriesAndReturnsLastResponse() = runBlocking {
        var attempts = 0
        val response = executeWithRetry("GET", maxRetries = 2, backoff = { 0L }) {
            attempts++
            FakeCall().also { it.respond(503, "busy") }
        }
        response.use {
            assertEquals(503, it.code)
            assertEquals("busy", it.body?.string())
        }
        assertEquals(3, attempts)
    }

    @Test
    fun getPropagatesIOExceptionAfterMaxRetries() = runBlocking {
        var attempts = 0
        try {
            executeWithRetry("GET", maxRetries = 2, backoff = { 0L }) {
                attempts++
                FakeCall { it.fail(IOException("timeout")) }
            }
            fail("IOException이 전파되어야 합니다")
        } catch (e: IOException) {
            assertEquals("timeout", e.message)
        }
        assertEquals(3, attempts)
    }

    @Test
    fun nonIdempotentRequestIsNotRetriedOn503OrIOException() = runBlocking {
        var postAttempts = 0
        val postResponse = executeWithRetry("POST", maxRetries = 2, backoff = { 0L }) {
            postAttempts++
            FakeCall().also { it.respond(503, "busy") }
        }
        postResponse.use { assertEquals(503, it.code) }
        assertEquals(1, postAttempts)

        var patchAttempts = 0
        try {
            executeWithRetry("PATCH", maxRetries = 2, backoff = { 0L }) {
                patchAttempts++
                FakeCall { it.fail(IOException("reset")) }
            }
            fail("IOException이 전파되어야 합니다")
        } catch (e: IOException) {
            assertEquals("reset", e.message)
        }
        assertEquals(1, patchAttempts)
    }

    @Test
    fun nonTransientStatusIsNotRetried() = runBlocking {
        var attempts = 0
        val response = executeWithRetry("GET", maxRetries = 2, backoff = { 0L }) {
            attempts++
            FakeCall().also { it.respond(404, "not found") }
        }
        response.use { assertEquals(404, it.code) }
        assertEquals(1, attempts)
    }

    @Test
    fun cancellationDuringRetryBackoffStopsWithoutFurtherCalls() = runBlocking {
        var attempts = 0
        val job = launch {
            executeWithRetry("GET", maxRetries = 2, backoff = { 10_000L }) {
                attempts++
                FakeCall { it.fail(IOException("offline")) }
            }
        }
        while (attempts == 0) yield()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals(1, attempts)
    }

    // ----- 가짜 OkHttp Call -----

    private class FakeCall(
        private val autoBehavior: ((FakeCall) -> Unit)? = null
    ) : Call {
        private val req: Request = Request.Builder()
            .url("https://api.github.com/repos/mdkdw1-ui/mydeepseek")
            .build()
        var callback: Callback? = null
        var enqueued = false
        var canceled = false
        // enqueue 전에 respond/fail을 호출한 경우 enqueue 시점에 전달합니다.
        private var pending: ((Callback) -> Unit)? = null

        override fun request(): Request = req

        override fun execute(): Response = throw UnsupportedOperationException("테스트는 enqueue만 씁니다")

        override fun enqueue(responseCallback: Callback) {
            callback = responseCallback
            enqueued = true
            val auto = autoBehavior
            if (auto != null) {
                auto(this)
                return
            }
            val deferred = pending
            pending = null
            deferred?.invoke(responseCallback)
        }

        override fun cancel() {
            canceled = true
        }

        override fun isCanceled(): Boolean = canceled

        override fun isExecuted(): Boolean = enqueued || canceled

        override fun timeout(): Timeout = Timeout.NONE

        override fun clone(): Call = this

        fun respond(code: Int, body: String) {
            val response = Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("status $code")
                .body(body.toResponseBody("text/plain".toMediaType()))
                .build()
            deliver { it.onResponse(this, response) }
        }

        fun fail(error: IOException) {
            deliver { it.onFailure(this, error) }
        }

        private fun deliver(block: (Callback) -> Unit) {
            val cb = callback
            if (cb == null) pending = block else block(cb)
        }
    }
}
