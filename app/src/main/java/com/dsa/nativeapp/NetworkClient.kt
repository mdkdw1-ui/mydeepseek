package com.dsa.nativeapp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** GitHub REST 호출 결과 (code/body를 구조 분해로 바로 쓸 수 있습니다). */
data class HttpResponse(val code: Int, val body: String)

/**
 * GitHub REST 호출의 재시도·백오프·성공 판정 정책.
 * 순수 함수로만 이뤄져 있어 네트워크 없이 단위 테스트로 확인합니다.
 */
object HttpPolicy {
    const val MAX_GET_RETRIES = 2

    private val IDEMPOTENT_METHODS = setOf("GET", "HEAD")
    private val TRANSIENT_STATUS = setOf(500, 502, 503, 504)
    private const val BASE_BACKOFF_MS = 300L
    private const val MAX_BACKOFF_MS = 2000L

    /** 같은 요청을 다시 보내도 안전한 메서드인지. GET·HEAD만 재시도합니다. */
    fun isIdempotent(method: String): Boolean =
        method.uppercase() in IDEMPOTENT_METHODS

    /** 일시적으로 다시 시도해 볼 수 있는 5xx 상태 코드인지. */
    fun isTransientStatus(code: Int): Boolean = code in TRANSIENT_STATUS

    fun isSuccess(code: Int): Boolean = code in 200..299

    /** attempt는 0부터 시작하는 실패 횟수입니다. */
    fun canRetry(method: String, attempt: Int, maxRetries: Int = MAX_GET_RETRIES): Boolean =
        isIdempotent(method) && attempt < maxRetries

    /** 재시도 전 대기 시간(ms). 300 → 600 → 1200 … 최대 2000ms. */
    fun backoffMillis(attempt: Int): Long {
        val exp = attempt.coerceIn(0, 10)
        return (BASE_BACKOFF_MS shl exp).coerceAtMost(MAX_BACKOFF_MS)
    }
}

/**
 * 로그·오류 문구에 토큰이 새지 않도록 가립니다.
 * Authorization 헤더 값, URL의 토큰 쿼리, GitHub 토큰 패턴을 모두 가립니다.
 */
object TokenMasker {
    private val BEARER = Regex("(?i)\\b(bearer|token)\\s+[A-Za-z0-9._\\-]+")
    private val BASIC = Regex("(?i)\\b(basic)\\s+[A-Za-z0-9+/=]+")
    private val GIT_CREDENTIAL = Regex("(?i)(x-access-token:)[^@\\s/]+")
    private val GITHUB_TOKENS = Regex(
        "\\b(?:gh[pousr]_[A-Za-z0-9_]{8,}|github_pat_[A-Za-z0-9_]{8,})\\b"
    )
    private val QUERY_SECRET = Regex(
        "(?i)([?&](?:access_token|token|api_key|apikey|key|secret)=)[^&\\s]+"
    )
    private val SENSITIVE_HEADERS = setOf(
        "authorization", "proxy-authorization", "cookie", "set-cookie",
        "x-api-key", "x-access-token"
    )

    fun maskToken(token: String): String = if (token.isBlank()) "(없음)" else "***"

    /** [token]을 알면 그 값을 그대로 지우고, 모르는 토큰도 패턴으로 가립니다. */
    fun sanitize(text: String, token: String = ""): String {
        var out = text
        if (token.length >= 8) out = out.replace(token, maskToken(token))
        out = BEARER.replace(out) { it.groupValues[1] + " ***" }
        out = BASIC.replace(out) { it.groupValues[1] + " ***" }
        out = GIT_CREDENTIAL.replace(out) { it.groupValues[1] + "***" }
        out = GITHUB_TOKENS.replace(out, "***")
        out = QUERY_SECRET.replace(out) { it.groupValues[1] + "***" }
        return out
    }

    fun maskHeader(name: String, value: String): String =
        if (name.lowercase() in SENSITIVE_HEADERS) "***" else sanitize(value)
}

/**
 * 안전한 네트워크 로깅 인터셉터.
 * 메서드·마스킹된 URL·상태 코드·소요 시간만 남기고 요청 본문과 인증 헤더는 남기지 않습니다.
 */
class SafeLoggingInterceptor(
    private val sink: (String) -> Unit = {}
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val started = System.nanoTime()
        val response = try {
            chain.proceed(request)
        } catch (e: IOException) {
            sink(formatFailure(request.method, request.url.toString(), e))
            throw e
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        sink(formatResponse(request.method, request.url.toString(), response.code, elapsedMs))
        return response
    }

    companion object {
        fun formatResponse(method: String, url: String, code: Int, elapsedMs: Long): String =
            "HTTP $code · $method ${TokenMasker.sanitize(url)} · ${elapsedMs}ms"

        fun formatFailure(method: String, url: String, error: IOException): String =
            "HTTP 실패 · $method ${TokenMasker.sanitize(url)} · ${GitHubErrors.describe(error)}"
    }
}

/** 네트워크 예외를 화면·로그에 보여 줄 짧은 문구로 바꿉니다. 취소는 그대로 전파합니다. */
object GitHubErrors {
    fun describe(e: Throwable): String = when (e) {
        is CancellationException -> throw e
        is SocketTimeoutException -> "네트워크 시간 초과: ${e.message ?: "응답 없음"}"
        is UnknownHostException -> "네트워크 오류: 호스트를 찾을 수 없음"
        is IOException -> "네트워크 오류: ${e.message ?: e.javaClass.simpleName}"
        else -> e.message ?: e.javaClass.simpleName
    }

    fun httpFailure(code: Int, body: String, maxChars: Int = 300): String =
        "HTTP $code: ${body.take(maxChars)}"
}

/**
 * 앱 공용 OkHttpClient 싱글톤.
 * - 연결 풀·타임아웃을 한 곳에서 공유합니다.
 * - GitHub REST 호출용 [client]는 리다이렉트를 따르지 않고(인증 헤더 보호),
 *   아티팩트/로그 다운로드용 [downloadClient]는 리다이렉트와 긴 읽기 시간을 허용합니다.
 */
object NetworkClient {
    const val CONNECT_TIMEOUT_SECONDS = 15L
    const val READ_TIMEOUT_SECONDS = 30L
    const val WRITE_TIMEOUT_SECONDS = 30L
    const val DOWNLOAD_READ_TIMEOUT_SECONDS = 120L

    private const val MAX_IDLE_CONNECTIONS = 5
    private const val KEEP_ALIVE_MINUTES = 5L

    const val USER_AGENT = "DSA-Native"

    private val connectionPool = ConnectionPool(
        MAX_IDLE_CONNECTIONS,
        KEEP_ALIVE_MINUTES,
        TimeUnit.MINUTES
    )

    private val safeLogging = SafeLoggingInterceptor { line -> AppLog.log(line) }

    /** GitHub REST API 호출용. 연결 풀을 공유하는 싱글톤입니다. */
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(connectionPool)
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            // API 호출은 302를 직접 해석하지 않고 상태 코드로 처리합니다(인증 헤더 노출 방지).
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(safeLogging)
            .build()
    }

    /**
     * 아티팩트·로그 다운로드용 클라이언트.
     * client에서 파생되어 커넥션 풀·디스패처를 그대로 공유합니다.
     * GitHub는 302로 서명된 URL을 주므로 리다이렉트를 따르며, OkHttp는 다른 호스트로
     * 넘어갈 때 Authorization 헤더를 자동으로 제거합니다.
     */
    val downloadClient: OkHttpClient by lazy {
        client.newBuilder()
            .readTimeout(DOWNLOAD_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }
}

/**
 * OkHttp [Call]을 코루틴으로 기다립니다. 코루틴이 취소되면 진행 중인 HTTP 호출도
 * 즉시 취소하고, 취소는 [CancellationException]으로 그대로 전파됩니다.
 */
suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation {
        try {
            cancel()
        } catch (_: Exception) {
            // 이미 종료된 호출이면 무시
        }
    }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) {
                cont.resumeWithException(e)
            }
        }

        override fun onResponse(call: Call, response: Response) {
            if (cont.isActive) {
                cont.resume(response)
            } else {
                // 응답이 도착하기 전에 코루틴이 취소됐으면 본문 누수를 막습니다.
                response.close()
            }
        }
    })
}

/**
 * 요청을 보내고, 네트워크 오류나 일시적 5xx가 나면 멱등한 메서드(GET·HEAD)에 한해
 * 지수 백오프로 다시 시도합니다. POST·PUT·PATCH는 중복 커밋 위험이 있어 재시도하지 않습니다.
 */
suspend fun executeWithRetry(
    method: String,
    maxRetries: Int = HttpPolicy.MAX_GET_RETRIES,
    backoff: (Int) -> Long = { HttpPolicy.backoffMillis(it) },
    newCall: () -> Call
): Response {
    var attempt = 0
    while (true) {
        val call = newCall()
        val response = try {
            call.awaitResponse()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            if (HttpPolicy.canRetry(method, attempt, maxRetries)) {
                delay(backoff(attempt))
                attempt++
                continue
            }
            throw e
        }
        if (HttpPolicy.isTransientStatus(response.code) &&
            HttpPolicy.canRetry(method, attempt, maxRetries)
        ) {
            response.close()
            delay(backoff(attempt))
            attempt++
            continue
        }
        return response
    }
}
