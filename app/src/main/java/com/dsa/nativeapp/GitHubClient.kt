package com.dsa.nativeapp

import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLEncoder

/**
 * GitHub REST API 클라이언트.
 * OkHttp 싱글톤([NetworkClient])을 공유하며, 모든 메서드는 suspend 함수입니다.
 * 호출 측에서 `Dispatchers.IO`(또는 코루틴)에서 실행하고, 코루틴이 취소되면
 * 진행 중인 HTTP 호출도 끊고 [CancellationException]을 그대로 전파합니다.
 */
class GitHubClient(private val token: String) {

    data class RunInfo(
        val id: Long,
        val status: String,
        val conclusion: String?,
        val headSha: String,
        val htmlUrl: String,
        val createdAt: String
    )

    data class ArtifactInfo(
        val id: Long,
        val name: String,
        val archiveDownloadUrl: String,
        val sizeBytes: Long
    )

    data class PutResult(val ok: Boolean, val commitSha: String?, val error: String?)

    companion object {
        private const val API = "https://api.github.com"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }

    private fun encodeQuery(value: String): String =
        URLEncoder.encode(value, "UTF-8")

    private fun encodePath(path: String): String {
        return path.split("/").joinToString("/") {
            URLEncoder.encode(it, "UTF-8").replace("+", "%20")
        }
    }

    /**
     * GitHub REST 호출. 공용 OkHttpClient로 실행하고, GET은 일시적 5xx·네트워크 오류 시
     * 재시도합니다([executeWithRetry]). 취소 예외는 삼키지 않고 그대로 던집니다.
     */
    private suspend fun request(
        method: String,
        url: String,
        body: JSONObject? = null
    ): HttpResponse {
        val builder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", NetworkClient.USER_AGENT)
        val payload = body?.let {
            it.toString().toByteArray(Charsets.UTF_8).toRequestBody(JSON_MEDIA_TYPE)
        }
        when (method) {
            "GET" -> builder.get()
            "HEAD" -> builder.head()
            "DELETE" -> if (payload != null) builder.delete(payload) else builder.delete()
            else -> builder.method(
                method,
                payload ?: ByteArray(0).toRequestBody(null)
            )
        }
        val request = builder.build()
        val response = executeWithRetry(
            method = method,
            newCall = { NetworkClient.client.newCall(request) }
        )
        response.use { resp ->
            val text = resp.body?.string().orEmpty()
            return HttpResponse(resp.code, text)
        }
    }

    /** 저장소의 현재 소스 파일들을 프롬프트에 넣을 수 있게 모아 옵니다. */
    suspend fun fetchSourceContext(owner: String, repo: String, branch: String): String {
        return try {
            // 브랜치 이름에 슬래시가 있으면 trees/<브랜치> 경로가 깨집니다.
            // ref를 커밋 SHA로 바꿔 트리를 조회합니다.
            val (refCode, refBody) = request(
                "GET", "$API/repos/$owner/$repo/git/ref/heads/$branch"
            )
            val treeRef = if (refCode == 200) {
                JSONObject(refBody).optJSONObject("object")
                    ?.optString("sha")?.ifBlank { null } ?: branch
            } else {
                branch
            }
            val (code, body) = request(
                "GET",
                "$API/repos/$owner/$repo/git/trees/$treeRef?recursive=1"
            )
            if (code !in 200..299) return ""
            val tree = JSONObject(body).optJSONArray("tree") ?: return ""
            val paths = mutableListOf<Pair<String, Int>>()
            for (i in 0 until tree.length()) {
                val item = tree.getJSONObject(i)
                val path = item.optString("path")
                if (item.optString("type") != "blob") continue
                if (path.contains("/build/") || path.startsWith(".git/")) continue
                // 아이콘·배경 drawable과 잘못 만든 *.gradle.kt는 프롬프트만 차지합니다.
                if (path.contains("/res/drawable")) continue
                if (path.endsWith(".gradle.kt")) continue
                if (path.endsWith(".kt") || path.endsWith(".kts") ||
                    path.endsWith(".xml")
                ) paths.add(path to item.optInt("size"))
            }
            // build.gradle.kts를 맨 앞에 둡니다. 뒤에 두면 핵심 파일이
            // 한도를 다 써서 버전 파일을 못 넣고, 제공자가 버전 값을
            // 추측하거나 파일이 없다고 거부합니다.
            // 그다음 큰 앱 소스부터 넣어 핵심 파일이 잘리지 않게 합니다.
            val sorted = paths.sortedWith(
                compareBy<Pair<String, Int>> {
                    when {
                        it.first.endsWith("build.gradle.kts") -> 0
                        it.first.contains("src/main/java") -> 1
                        else -> 2
                    }
                }.thenByDescending { it.second }
            ).map { it.first }
            val sb = StringBuilder()
            var includedJava = 0
            val hasJava = sorted.any { it.contains("src/main/java") }
            for (path in sorted) {
                // 파일이 많으면 수십 번 호출되므로 취소 신호를 사이사이 확인합니다.
                currentCoroutineContext().ensureActive()
                val (c, b) = request(
                    "GET",
                    "$API/repos/$owner/$repo/contents/${encodePath(path)}?ref=${encodeQuery(branch)}"
                )
                if (c !in 200..299) continue
                val encoded = JSONObject(b).optString("content")
                    .replace("\n", "")
                if (encoded.isEmpty()) continue
                val content = String(
                    Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8
                )
                // 무료 제공자 입력 한계를 넘으면 뒷부분이 잘려 파일이
                // 없다고 거부합니다. 전체 42,000자를 넘기지 않되,
                // build.gradle.kts와 핵심 파일 1개는 한도를 넘어도 넣고,
                // 큰 파일을 건너뛴 뒤에도 작은 파일은 계속 채웁니다.
                // Java 파일이 없는 저장소에서는 한도가 영원히 안 걸려
                // XML만으로 프롬프트가 한없이 커졌습니다.
                if ((includedJava >= 1 || !hasJava) && sb.isNotEmpty() &&
                    sb.length + minOf(content.length, 10000) > 24000
                ) {
                    continue
                }
                if (path.contains("src/main/java")) includedJava++
                sb.append("\n--- 현재 파일: ").append(path).append(" ---\n")
                // 파일 하나를 14,000자에서 자르면 핵심 파일 뒷부분이 사라진 채
                // 전체 재출력을 요구하게 됩니다. 45,000자까지는 통째로 넣고,
                // 그래도 잘리면 잘렸다고 명시해 부분 소스로 재작성하지 않게 합니다.
                sb.append(content.take(10000))
                if (content.length > 10000) {
                    sb.append(
                        "\n[주의: 이 파일은 ${content.length}자 중 앞부분만 " +
                            "제공됐습니다. 전체 재출력하지 말고 ===PATCH:=== 형식으로 " +
                            "바꿀 부분만 출력하세요. 뒷부분이 필요 없다고 거부하지 마세요.]"
                    )
                }
                sb.append("\n")
            }
            sb.toString()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ""
        }
    }

    suspend fun fetchFileContent(
        owner: String, repo: String, path: String, branch: String
    ): String? {
        return try {
            val (code, body) = request(
                "GET",
                "$API/repos/$owner/$repo/contents/${encodePath(path)}?ref=${encodeQuery(branch)}"
            )
            if (code !in 200..299) return null
            val obj = JSONObject(body)
            val encoded = obj.optString("content").replace("\n", "")
            if (encoded.isEmpty()) {
                // 빈 파일은 없는 파일이 아닙니다. 예전에는 빈 파일에
                // PATCH하면 "현재 파일 없음"으로 실패했습니다.
                // 1MB 넘는 파일은 Contents API가 내용을 주지 않습니다.
                if (obj.optInt("size") == 0) return ""
                AppLog.log(
                    "파일 내용을 받지 못했습니다 · $path · " +
                        "${obj.optInt("size")} bytes (1MB 초과 가능)"
                )
                return null
            }
            String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    suspend fun validateToken(): String? {
        return try {
            val (code, text) = request("GET", "$API/user")
            if (code == 200) JSONObject(text).optString("login").ifBlank { null } else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** 새 저장소 생성. 성공하면 true. */
    suspend fun createRepo(name: String, isPrivate: Boolean, description: String): Boolean {
        return try {
            val body = JSONObject()
                .put("name", name)
                .put("private", isPrivate)
                .put("description", description)
                .put("auto_init", true)
            val (code, _) = request("POST", "$API/user/repos", body)
            code == 201
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    suspend fun repoExists(owner: String, repo: String): Boolean {
        return try {
            val (code, _) = request("GET", "$API/repos/$owner/$repo")
            code == 200
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    // true=있음, false=없음(404), null=조회 실패(있을 수 있으므로 덮어쓰면 안 됨)
    suspend fun fileExists(owner: String, repo: String, path: String, branch: String): Boolean? {
        return try {
            val url = "$API/repos/$owner/$repo/contents/${encodePath(path)}?ref=${encodeQuery(branch)}"
            when (request("GET", url).code) {
                200 -> true
                404 -> false
                else -> null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun getFileSha(owner: String, repo: String, path: String, branch: String): String? {
        val url = "$API/repos/$owner/$repo/contents/${encodePath(path)}?ref=${encodeQuery(branch)}"
        val (code, text) = request("GET", url)
        if (code != 200) return null
        return JSONObject(text).optString("sha").ifBlank { null }
    }

    /**
     * 파일 하나를 생성/수정 커밋합니다.
     * 기존 파일이면 현재 SHA를 읽어 함께 보냅니다.
     */
    suspend fun putFile(
        owner: String,
        repo: String,
        path: String,
        content: ByteArray,
        message: String,
        branch: String
    ): PutResult {
        return try {
            val sha = getFileSha(owner, repo, path, branch)
            val body = JSONObject()
                .put("message", message)
                .put("content", Base64.encodeToString(content, Base64.NO_WRAP))
                .put("branch", branch)
            if (sha != null) body.put("sha", sha)

            val url = "$API/repos/$owner/$repo/contents/${encodePath(path)}"
            val (code, text) = request("PUT", url, body)
            if (code == 200 || code == 201) {
                val commitSha = JSONObject(text).optJSONObject("commit")?.optString("sha")
                PutResult(true, commitSha, null)
            } else {
                PutResult(false, null, GitHubErrors.httpFailure(code, text))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PutResult(false, null, GitHubErrors.describe(e))
        }
    }

    /**
     * 여러 파일을 커밋 하나로 묶어 push합니다.
     * 파일마다 커밋하면 그 수만큼 Actions 빌드가 돌아가므로,
     * Git Trees API로 한 번에 올려 빌드가 마지막 1개만 돌게 합니다.
     */
    suspend fun putFiles(
        owner: String,
        repo: String,
        branch: String,
        files: List<Pair<String, ByteArray>>,
        message: String
    ): PutResult {
        return try {
            val base = "$API/repos/$owner/$repo/git"

            // 현재 브랜치 머리 커밋 (빈 저장소면 없음)
            val (refCode, refText) = request("GET", "$base/ref/heads/$branch")
            if (refCode != 200 && refCode != 404 && refCode != 409) {
                return PutResult(false, null, "브랜치 조회 실패 HTTP $refCode")
            }
            val headSha = if (refCode == 200) {
                JSONObject(refText).optJSONObject("object")?.optString("sha")
                    ?.ifBlank { null }
            } else {
                null
            }
            val baseTreeSha = if (headSha != null) {
                val (commitCode, commitText) = request("GET", "$base/commits/$headSha")
                if (commitCode != 200) {
                    return PutResult(false, null, "커밋 조회 실패 HTTP $commitCode")
                }
                JSONObject(commitText).optJSONObject("tree")?.optString("sha")
                    ?.ifBlank { null }
            } else {
                null
            }

            // 빈 저장소는 blob 생성이 409로 막히므로, 먼저 README를
            // Contents API로 만들어 첫 커밋을 둡니다.
            var effectiveHead = headSha
            var effectiveBaseTree = baseTreeSha
            if (effectiveHead == null) {
                val initBody = JSONObject()
                    .put("message", "init")
                    .put("branch", branch)
                    .put(
                        "content",
                        Base64.encodeToString(
                            "# $repo\n".toByteArray(), Base64.NO_WRAP
                        )
                    )
                val (initCode, _) = request(
                    "PUT",
                    "$API/repos/$owner/$repo/contents/README.md",
                    initBody
                )
                if (initCode != 201 && initCode != 200) {
                    return PutResult(false, null, "빈 저장소 초기화 실패 HTTP $initCode")
                }
                if (initCode == 201 || initCode == 200) {
                    val (rCode, rText) = request(
                        "GET", "$base/ref/heads/$branch"
                    )
                    if (rCode == 200) {
                        effectiveHead = JSONObject(rText)
                            .optJSONObject("object")?.optString("sha")
                            ?.ifBlank { null }
                    }
                    if (effectiveHead != null) {
                        val (cCode, cText) = request(
                            "GET", "$base/commits/$effectiveHead"
                        )
                        if (cCode == 200) {
                            effectiveBaseTree = JSONObject(cText)
                                .optJSONObject("tree")?.optString("sha")
                                ?.ifBlank { null }
                        }
                    }
                }
            }

            if (effectiveHead != null && effectiveBaseTree == null) {
                return PutResult(false, null, "base_tree 조회 실패 · 기존 파일 보호를 위해 중단")
            }

            // 파일별 blob 생성
            val entries = JSONArray()
            for ((path, content) in files) {
                currentCoroutineContext().ensureActive()
                val blobBody = JSONObject()
                    .put("content", Base64.encodeToString(content, Base64.NO_WRAP))
                    .put("encoding", "base64")
                val (blobCode, blobText) = request("POST", "$base/blobs", blobBody)
                if (blobCode != 201) {
                    return PutResult(false, null, "$path blob 실패 HTTP $blobCode: ${blobText.take(200)}")
                }
                entries.put(
                    JSONObject()
                        .put("path", path)
                        .put("mode", "100644")
                        .put("type", "blob")
                        .put("sha", JSONObject(blobText).optString("sha"))
                )
            }

            // 트리 생성
            val treeBody = JSONObject().put("tree", entries)
            if (effectiveBaseTree != null) treeBody.put("base_tree", effectiveBaseTree)
            val (treeCode, treeText) = request("POST", "$base/trees", treeBody)
            if (treeCode != 201) {
                return PutResult(false, null, "트리 생성 실패 HTTP $treeCode: ${treeText.take(200)}")
            }
            val treeSha = JSONObject(treeText).optString("sha")

            // 커밋 생성
            val parents = JSONArray()
            if (effectiveHead != null) parents.put(effectiveHead)
            val commitBody = JSONObject()
                .put("message", message)
                .put("tree", treeSha)
                .put("parents", parents)
            val (newCommitCode, newCommitText) = request("POST", "$base/commits", commitBody)
            if (newCommitCode != 201) {
                return PutResult(false, null, "커밋 생성 실패 HTTP $newCommitCode: ${newCommitText.take(200)}")
            }
            val newCommitSha = JSONObject(newCommitText).optString("sha")

            // 브랜치 이동
            val (updateCode, updateText) = if (effectiveHead != null) {
                request(
                    "PATCH", "$base/refs/heads/$branch",
                    JSONObject().put("sha", newCommitSha).put("force", false)
                )
            } else {
                request(
                    "POST", "$base/refs",
                    JSONObject().put("ref", "refs/heads/$branch").put("sha", newCommitSha)
                )
            }
            if (updateCode != 200 && updateCode != 201) {
                return PutResult(false, null, "브랜치 갱신 실패 HTTP $updateCode: ${updateText.take(200)}")
            }
            PutResult(true, newCommitSha, null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PutResult(false, null, GitHubErrors.describe(e))
        }
    }

    private fun parseRun(obj: JSONObject): RunInfo {
        return RunInfo(
            id = obj.optLong("id"),
            status = obj.optString("status"),
            conclusion = if (obj.isNull("conclusion")) null else obj.optString("conclusion"),
            headSha = obj.optString("head_sha"),
            htmlUrl = obj.optString("html_url"),
            createdAt = obj.optString("created_at")
        )
    }

    suspend fun latestRun(owner: String, repo: String, branch: String): RunInfo? {
        return try {
            val url = "$API/repos/$owner/$repo/actions/runs?branch=${encodeQuery(branch)}&per_page=1"
            val (code, text) = request("GET", url)
            if (code != 200) return null
            val runs = JSONObject(text).optJSONArray("workflow_runs") ?: return null
            if (runs.length() == 0) null else parseRun(runs.getJSONObject(0))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 특정 커밋의 실행을 찾습니다. 최신 실행만 보면 그 사이 새 push가
     * 있을 때 옛 커밋 빌드 완료를 영원히 놓칩니다.
     */
    suspend fun runForCommit(
        owner: String,
        repo: String,
        branch: String,
        commitSha: String
    ): RunInfo? {
        return try {
            val url = "$API/repos/$owner/$repo/actions/runs" +
                "?branch=${encodeQuery(branch)}&per_page=20"
            val (code, text) = request("GET", url)
            if (code != 200) return null
            val runs = JSONObject(text).optJSONArray("workflow_runs")
                ?: return null
            for (i in 0 until runs.length()) {
                val run = parseRun(runs.getJSONObject(i))
                if (run.headSha == commitSha ||
                    run.headSha.startsWith(commitSha.take(7))
                ) {
                    return run
                }
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    suspend fun getRun(owner: String, repo: String, runId: Long): RunInfo? {
        return try {
            val (code, text) = request("GET", "$API/repos/$owner/$repo/actions/runs/$runId")
            if (code != 200) null else parseRun(JSONObject(text))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    suspend fun listArtifacts(owner: String, repo: String, runId: Long): List<ArtifactInfo> {
        return try {
            val url = "$API/repos/$owner/$repo/actions/runs/$runId/artifacts"
            val (code, text) = request("GET", url)
            if (code != 200) return emptyList()
            val arr = JSONObject(text).optJSONArray("artifacts") ?: return emptyList()
            val result = mutableListOf<ArtifactInfo>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                // 만료된 아티팩트는 받아도 실패합니다.
                if (obj.optBoolean("expired")) continue
                result.add(
                    ArtifactInfo(
                        id = obj.optLong("id"),
                        name = obj.optString("name"),
                        archiveDownloadUrl = obj.optString("archive_download_url"),
                        sizeBytes = obj.optLong("size_in_bytes")
                    )
                )
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * 인증이 필요한 다운로드 URL(아티팩트/로그)을 파일로 받습니다.
     * GitHub는 302로 서명된 저장소 URL을 주므로, OkHttp가 리다이렉트를 따라가되
     * 다른 호스트로 넘어갈 때 Authorization 헤더를 자동으로 제거합니다.
     * 코루틴이 취소되면 진행 중인 다운로드도 즉시 끊습니다.
     */
    suspend fun downloadToFile(url: String, dest: File): Boolean {
        try {
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", NetworkClient.USER_AGENT)
                .build()
            val call = NetworkClient.downloadClient.newCall(request)
            val job = currentCoroutineContext()[Job]
            val registration = job?.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }
            try {
                call.awaitResponse().use { response ->
                    if (response.code != 200) return false
                    val body = response.body ?: return false
                    val saved = withContext(Dispatchers.IO) {
                        dest.parentFile?.mkdirs()
                        dest.outputStream().use { output ->
                            body.byteStream().use { input -> input.copyTo(output) }
                        }
                        dest.exists() && dest.length() > 0
                    }
                    return saved
                }
            } finally {
                registration?.dispose()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            // 취소 때문에 끊긴 IOException이면 취소로 바꿔 전파합니다.
            currentCoroutineContext().ensureActive()
            return false
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            return false
        }
    }

    suspend fun downloadRunLogs(owner: String, repo: String, runId: Long, destZip: File): Boolean {
        return downloadToFile("$API/repos/$owner/$repo/actions/runs/$runId/logs", destZip)
    }
}
