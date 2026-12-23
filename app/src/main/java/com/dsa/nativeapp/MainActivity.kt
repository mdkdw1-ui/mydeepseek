package com.dsa.nativeapp

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.dsa.nativeapp.databinding.ActivityMainBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipInputStream

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var settings: SettingsStore
    private var deepThinkOn = false

    private val uiHandler = Handler(Looper.getMainLooper())

    // 에이전트 상태
    private var agentRunning = false
    private var agentTurn = 0
    private var lastCaptured = ""
    private var baselineText = ""
    // 전송 전 응답 블록 수와 생성중을 본 적 있는지. 새 응답이 이전과
    // 글자까지 같은 DONE 하나뿐이면 baseline과 같아 영원히 새 응답으로
    // 인정되지 않았습니다. 블록 수가 늘었거나 생성중을 거쳐 끝났으면
    // 같은 글자라도 새 응답입니다.
    private var baselineCount = 0
    private var sawGenerating = false
    // 늦게 도착한 콜백(전송 확인·폴링·제공자 전환 타이머·소스 가져오기)이
    // 다음 턴/다음 작업에 끼어들지 않게 하는 세대 번호입니다.
    private var agentSeq = 0
    private var pollSeq = 0
    private var submitSeq = 0
    private var switchSeq = 0
    private var pendingBuildCommit: String? = null
    private var currentProvider = "deepseek"
    private var agentStartProvider = "deepseek"
    private var lastAgentPrompt = ""
    // 한도가 확인된 제공자와 그 시각. 턴이 바뀌어도 60분간은 같은 곳으로
    // 되돌아가지 않습니다. 예전 코드는 턴마다 이 기록을 지워서, Gemini·ChatGPT
    // 한도 뒤 두 턴쯤 지나면 같은 작업 안에서 또 그쪽으로 보냈습니다.
    private val limitTriedProviders = mutableMapOf<String, Long>()
    // 이번 프롬프트에서 무응답·계정 오류로 이미 넘어간 제공자. 한도가
    // 아니므로 60분 쿨다운에 넣지 않고, 같은 프롬프트를 세 곳 모두에
    // 보내 봤으면 멈추는 데만 씁니다. 새 턴이 시작되면 비웁니다.
    private val noResponseTriedProviders = mutableSetOf<String>()

    private fun isLimitCooling(provider: String): Boolean {
        val hitAt = limitTriedProviders[provider] ?: return false
        if (System.currentTimeMillis() - hitAt >= LIMIT_COOLDOWN_MS) {
            limitTriedProviders.remove(provider)
            return false
        }
        return true
    }
    private var pendingProviderSend: (() -> Unit)? = null
    // 에이전트 시작 시 현재 소스를 가져오는 코루틴. 중지하면 진행 중인 호출도 끊습니다.
    private var sourceFetchJob: Job? = null
    private var correctionNeeded = false
    private var reloadedWhileWaiting = false
    private var stableCount = 0
    // ChatGPT "계정이 변경되었습니다" 오류의 다시 시도 클릭 횟수와 마지막
    // 클릭 시점(폴링 시도 번호). 응답 읽기 스크립트 안에서 매초 누르면
    // 같은 메시지가 여러 번 재전송될 수 있어, 횟수와 간격을 제한합니다.
    private var accountRetryCount = 0
    private var lastAccountRetryAttempt = -100
    private var currentTask = ""
    private var agentInstruction = ""
    private val transcript = StringBuilder()
    private var lastResponseText = ""
    private var sourceContext = ""

    // 응답에서 추출한 파일/명령
    private val pendingFiles = LinkedHashMap<String, FileBlockParser.FileBlock>()
    private val pendingCmds = mutableListOf<FileBlockParser.CmdBlock>()

    // 빌드 상태
    private var pollingBuild = false
    private var buildFixAttempts = 0

    // Termux 권한 승인 후 이어서 실행할 명령
    private var pendingTermux: Pair<String, (Int, String) -> Unit>? = null

    companion object {
        private const val TAG = "DsaNative"
        private const val START_URL = "https://chat.deepseek.com/"
        private const val GEMINI_URL = "https://gemini.google.com/app"
        private const val PERPLEXITY_URL = "https://www.perplexity.ai/"
        private const val CHATGPT_URL = "https://chatgpt.com/"
        private val PROVIDERS = listOf("deepseek", "gemini", "perplexity", "chatgpt")
        private const val MAX_AGENT_TURNS = 5
        private const val MAX_WAIT_SECONDS = 900
        private const val MAX_FIX_ATTEMPTS = 3
        private const val LIMIT_COOLDOWN_MS = 60L * 60L * 1000L
        private const val TERMUX_PERMISSION = "com.termux.permission.RUN_COMMAND"
        private const val REQUEST_TERMUX_PERMISSION = 1001
        private const val REQUEST_NOTIFICATION_PERMISSION = 1002
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(this)
        installCrashLogger()
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (e: Exception) {
            "?"
        }
        AppLog.log("DSA Native v$version")
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // 상태바/내비게이션 바/키보드와 겹치지 않게 Edge-to-Edge + WindowInsets 적용.
        // 헤더는 상태바 뒤까지 배경을 늘리고, 하단 입력 패널은 키보드 위로 올라오게
        // bottom margin을 인셋만큼 조절해 WebView와 입력창이 깨지지 않게 합니다.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, binding.root).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        val density = resources.displayMetrics.density
        val headerBaseTop = binding.headerBar.paddingTop
        val panelBaseBottom =
            (binding.inputPanel.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
        val panelExtraGap = (4 * density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            if (view.paddingLeft != bars.left || view.paddingRight != bars.right) {
                view.setPadding(bars.left, 0, bars.right, 0)
            }
            val headerTop = headerBaseTop + bars.top
            if (binding.headerBar.paddingTop != headerTop) {
                binding.headerBar.updatePadding(top = headerTop)
            }
            val bottomInset = maxOf(bars.bottom, ime.bottom)
            val panelParams =
                binding.inputPanel.layoutParams as ViewGroup.MarginLayoutParams
            val targetBottom = panelBaseBottom + bottomInset +
                if (bottomInset > 0) panelExtraGap else 0
            if (panelParams.bottomMargin != targetBottom) {
                panelParams.bottomMargin = targetBottom
                binding.inputPanel.layoutParams = panelParams
            }
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)

        settings = SettingsStore(this)
        // 로그인 세션이 든 WebView를 USB 디버깅으로 열어 두지 않습니다.
        WebView.setWebContentsDebuggingEnabled(false)

        setupWebView()
        setupControls()
        setupBackNavigation()

        binding.webView.loadUrl(START_URL)
        status("저장소: ${settings.repoLabel()} · DeepSeek 연결 중")
    }

    // ---------- WebView ----------

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val webSettings = binding.webView.settings
        webSettings.javaScriptEnabled = true
        webSettings.domStorageEnabled = true
        webSettings.databaseEnabled = true
        webSettings.loadWithOverviewMode = true
        webSettings.useWideViewPort = true
        webSettings.builtInZoomControls = false
        webSettings.displayZoomControls = false
        webSettings.mediaPlaybackRequiresUserGesture = false

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(binding.webView, true)
        }

        binding.webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url?.contains("chat.deepseek.com") == true ||
                    url?.contains("gemini.google.com") == true ||
                    url?.contains("perplexity.ai") == true ||
                    url?.contains("chatgpt.com") == true
                ) {
                    status(
                        "${providerLabel()} 로그인 세션 · 저장소 ${settings.repoLabel()}"
                    )
                }
                val hostMatches = when (currentProvider) {
                    "gemini" -> url?.contains("gemini.google.com") == true
                    "chatgpt" -> url?.contains("chatgpt.com") == true
                    "perplexity" -> url?.contains("perplexity.ai") == true
                    else -> url?.contains("chat.deepseek.com") == true
                }
                val pending = pendingProviderSend
                if (pending != null && hostMatches) {
                    pendingProviderSend = null
                    binding.webView.postDelayed({ pending() }, 1500)
                }
            }
        }

        binding.webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                Log.d(TAG, "${consoleMessage.message()} @ ${consoleMessage.lineNumber()}")
                return true
            }
        }
    }

    private fun setupControls() {
        binding.reloadButton.setOnClickListener {
            binding.webView.reload()
            status("새로고침")
        }

        binding.chipFixBuild.setOnClickListener { fillPrompt("빌드 오류 수정") }
        binding.chipUiUpgrade.setOnClickListener { fillPrompt("UI 고급화") }
        binding.chipCodeReview.setOnClickListener { fillPrompt("코드 점검") }
        binding.chipAddTests.setOnClickListener { fillPrompt("테스트 추가") }
        binding.chipRecent.setOnClickListener { showRecentInstructionsDialog() }

        binding.newChatButton.setOnClickListener {
            if (agentRunning) {
                toast("에이전트 실행 중에는 새 대화를 열 수 없습니다.")
                return@setOnClickListener
            }
            binding.webView.loadUrl(providerUrl())
            status("새 대화 열기 · ${providerLabel()}")
        }

        binding.deepThinkButton.setOnClickListener {
            if (agentRunning) {
                toast("에이전트 실행 중에는 제공자를 바꿀 수 없습니다.")
                return@setOnClickListener
            }
            val index = PROVIDERS.indexOf(currentProvider)
            val next = PROVIDERS[(index + 1) % PROVIDERS.size]
            switchProvider(next) {
                status("${providerLabel()}로 전환했습니다")
            }
        }
        updateProviderButton()

        binding.sendButton.setOnClickListener {
            sendPrompt()
        }

        binding.agentButton.setOnClickListener {
            startAgent()
        }

        binding.stopButton.setOnClickListener {
            stopAgent("사용자 중지")
        }

        binding.logButton.setOnClickListener {
            showLogDialog()
        }

        binding.termuxButton.setOnClickListener {
            runTermuxCommand("pwd && whoami && date") { exitCode, output ->
                if (output.isNotBlank()) toast(output.take(400))
                else toast("Termux 완료 · exit $exitCode")
            }
        }

        binding.settingsButton.setOnClickListener {
            showSettingsDialog()
        }

        binding.newAppButton.setOnClickListener {
            showNewAppDialog()
        }

        binding.pushButton.setOnClickListener {
            manualPush()
        }

        binding.buildButton.setOnClickListener {
            checkBuildManually()
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.webView.canGoBack()) {
                    binding.webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    // ---------- 에이전트 ----------

    private fun startAgent(taskOverride: String? = null) {
        if (agentRunning) {
            toast("이미 에이전트가 실행 중입니다.")
            return
        }

        val task = taskOverride ?: binding.promptInput.text?.toString()?.trim().orEmpty()
        if (task.isEmpty()) {
            toast("작업 지시를 입력하세요.")
            return
        }
        if (taskOverride == null) settings.addRecentInstruction(task)

        if (taskOverride == null) buildFixAttempts = 0
        requestNotificationPermission()
        agentSeq++
        val seq = agentSeq
        agentRunning = true
        updateBackgroundWork()
        agentTurn = 0
        agentStartProvider = currentProvider
        // 무응답 기록은 작업 단위로만 유지합니다. 턴마다 지우면
        // 무응답으로 넘어간 제공자를 바로 다음 턴에 다시 골라
        // 120초를 또 기다립니다. 새 작업에서는 지우므로 수동
        // 선택까지 오래 막는 일은 없습니다.
        noResponseTriedProviders.clear()
        currentTask = task
        agentInstruction = task
        transcript.setLength(0)
        lastCaptured = ""
        stableCount = 0
        pendingFiles.clear()
        pendingCmds.clear()
        correctionNeeded = false

        binding.agentButton.isEnabled = false
        binding.stopButton.visibility = View.VISIBLE
        if (taskOverride == null) binding.promptInput.text?.clear()

        AppLog.log("에이전트 시작 · 지시: ${task.take(100)}")
        status("에이전트 시작 · ${providerLabel(currentProvider)}")
        if (currentProvider == "deepseek") forceDeepThink(showToast = false)
        status("현재 소스 가져오는 중")
        // 수동 Thread 대신 IO 디스패처 코루틴을 씁니다. 화면이 닫히면
        // lifecycleScope가 취소하고, OkHttp 호출도 함께 끊깁니다.
        sourceFetchJob?.cancel()
        sourceFetchJob = lifecycleScope.launch {
            val fetched = withContext(Dispatchers.IO) {
                if (settings.token.isNotBlank()) {
                    GitHubClient(settings.token).fetchSourceContext(
                        settings.owner, settings.repo, settings.branch
                    )
                } else ""
            }
            // 중지 후 새 작업을 시작한 경우 옛 소스로 새 작업을
            // 보내지 않습니다.
            if (agentRunning && seq == agentSeq) {
                sourceContext = fetched
                AppLog.log("현재 소스 ${sourceContext.length}자 확보")
                sendAgentTurn()
            }
        }
    }

    private fun formatRules(): String {
        return """
            출력 규칙 (반드시 지킬 것):
            1. 파일을 만들거나 수정할 때는 아래 형식으로만 출력해. 코드펜스로 감싸지 마. 이 형식을 지키지 않으면 파일이 저장되지 않아.
            ===FILE: 저장소 기준 상대 경로===
            파일 전체 내용
            ===END===
            2. 작은 파일은 전체 내용을 출력해. 큰 파일(아래 소스가 잘려 제공된 파일)은 전체 재출력하지 말고 아래 PATCH 형식으로 바꿀 부분만 출력해. 찾기 부분은 제공된 소스에서 글자 그대로 복사해.
            ===PATCH: 저장소 기준 상대 경로===
            ---찾기---
            기존 코드
            ---바꾸기---
            새 코드
            ===END===
            3. CMD 블록은 쓰지 마. 저장소 탐색이나 파일 확인을 위한 명령도 금지야. 수정 대상 소스가 아래에 제공되니, 그걸 보고 수정된 파일을 ===FILE:=== 형식으로 바로 출력해.
            4. 설명은 한국어로 짧게 써.
            5. 앱 코드를 수정했으면 app/build.gradle.kts의 versionName을 0.01 올리고(예: 1.00 -> 1.01) versionCode도 1 올려서, 그 파일 전체를 함께 출력해.
            6. 화면 아래쪽 버튼이 시스템 내비게이션 바와 겹치지 않게, 루트 뷰에 WindowInsets(systemBars + ime) 여백을 적용해.
            7. 작업이 끝나면 응답 마지막 줄에 DONE 이라고 써.
            8. .github/workflows/android.yml과 app/build.gradle.kts의 서명 설정(KEYSTORE 환경변수 블록)은 삭제하거나 바꾸지 마.
            9. Termux 명령에 gh CLI를 쓰지 마. 빌드 실패 로그는 앱이 자동으로 제공하니 CMD로 조회하지 마.
            10. 아래에 제공된 파일만으로 수정해. 제공되지 않은 파일은 건드리지 말고, 파일이 없다고 거부하지 마. versionCode를 현재보다 낮추지 마. 서명 환경변수 이름(KEYSTORE_PATH 등)을 바꾸지 마.
        """.trimIndent()
    }

    private fun contextBlock(): String {
        val files = if (pendingFiles.isEmpty()) {
            "아직 없음"
        } else {
            pendingFiles.keys.joinToString(", ")
        }
        val lastSummary = lastResponseText
            .substringBefore("===FILE:")
            .trim()
            .take(600)
        return """
            [작업 맥락 - 이전 대화가 없어도 이 내용만으로 이어서 진행해줘]
            현재 저장소: ${settings.repoLabel()} (안드로이드 앱, Kotlin, GitHub Actions로 APK 빌드)
            원래 작업 지시: $agentInstruction
            지금까지 받은 파일: $files
            직전 답변 요약: ${if (lastSummary.isEmpty()) "없음" else lastSummary}
            이미 받은 파일은 다시 출력하지 말고, 남은 작업만 출력해줘.

            [현재 소스 파일들]
            ${sourceContext.ifEmpty { "(가져오지 못함)" }}
        """.trimIndent()
    }

    private fun sendAgentTurn() {
        if (!agentRunning) return

        val prompt = if (correctionNeeded) {
            correctionNeeded = false
            """
            ${contextBlock()}

            방금 답변에서 파일 블록을 찾지 못해 저장하지 못했어.
            원래 작업 지시에 필요한 파일들을 설명 없이 아래 형식으로 출력해. 코드펜스로 감싸지 마.

            ${formatRules()}
            """.trimIndent()
        } else if (agentTurn == 0) {
            """
            [DSA 코딩 에이전트]
            현재 저장소: ${settings.repoLabel()} (안드로이드 앱, Kotlin, GitHub Actions로 APK 빌드)

            작업:
            $agentInstruction

            ${formatRules()}

            [현재 소스 파일들]
            ${sourceContext.ifEmpty { "(가져오지 못함)" }}
            """.trimIndent()
        } else {
            """
            ${contextBlock()}

            이전 답변을 이어서 진행해줘. 아직 끝나지 않았다면 남은 파일/명령만 같은 형식으로 출력하고, 완료됐으면 마지막 줄에 DONE 이라고 써.

            ${formatRules()}
            """.trimIndent()
        }

        lastCaptured = ""
        stableCount = 0
        reloadedWhileWaiting = false
        lastAgentPrompt = prompt
        val provider = chooseProviderForTurn(agentTurn)
        status(
            "에이전트 요청 전송 · ${agentTurn + 1}/$MAX_AGENT_TURNS · " +
                providerLabel(provider)
        )
        switchProvider(
            provider,
            freshChat = provider == "gemini" || provider == "chatgpt"
        ) {
            if (currentProvider == "deepseek") forceDeepThink(showToast = false)
            if (currentProvider != "deepseek") {
                dismissGeminiDialogs()
                uiHandler.postDelayed({ dismissGeminiDialogs() }, 1200)
            }
            // 전송 전 마지막 응답을 기록해 옛 응답을 새 응답으로 오인하지 않게 합니다.
            runJs(RESPONSE_SCRIPT) { decoded ->
                try {
                    val obj = JSONObject(decoded)
                    baselineText = obj.optString("text").trim()
                    baselineCount = obj.optInt("count")
                } catch (e: Exception) {
                    baselineText = ""
                    baselineCount = 0
                }
                sawGenerating = false
                AppLog.log("전송 전 기존 응답 ${baselineText.length}자 기록")
                submitPrompt(prompt, isAgent = true)
                val chain = ++pollSeq
                uiHandler.postDelayed({ pollResponse(0, chain) }, 1800)
            }
        }
    }

    private fun pollResponse(attempt: Int, chain: Int = pollSeq) {
        if (!agentRunning || chain != pollSeq) return
        if (attempt == 0) {
            accountRetryCount = 0
            lastAccountRetryAttempt = -100
        }
        if (attempt >= MAX_WAIT_SECONDS) {
            finishAgent(
                "응답 시간 초과",
                if (transcript.isNotEmpty()) saveTranscript() else null
            )
            handlePendingBlocks()
            return
        }

        runJs(RESPONSE_SCRIPT) { decoded ->
            if (!agentRunning || chain != pollSeq) return@runJs
            try {
                val result = JSONObject(decoded)
                val text = result.optString("text").trim()
                val generating = result.optBoolean("generating")
                val looksLikePrompt = text.contains("--- 현재 파일:") ||
                    text.contains("[현재 소스 파일들]") ||
                    text.contains("versionCode를 현재보다") ||
                    text.contains("===FILE: 저장소")
                if (generating) sawGenerating = true
                val sameAsBaseline = text == baselineText
                val isNew = text.isNotBlank() && !looksLikePrompt &&
                    (!sameAsBaseline ||
                        result.optInt("count") > baselineCount ||
                        (sawGenerating && !generating && isDoneText(text)))

                // 계정 변경 오류는 다시 시도를 최대 3번, 15초 간격으로만
                // 누릅니다. 예전 코드는 응답을 읽을 때마다(매초) 눌러 같은
                // 메시지가 여러 번 재전송될 수 있었고, 전송 전 기준 응답을
                // 읽을 때도 눌러 옛 메시지가 다시 보내질 수 있었습니다.
                val accountChanged = result.optBoolean("accountChanged")
                if (accountChanged && !isNew && accountRetryCount < 3 &&
                    attempt >= 10 &&
                    attempt - lastAccountRetryAttempt >= 15
                ) {
                    lastAccountRetryAttempt = attempt
                    accountRetryCount++
                    val retryNo = accountRetryCount
                    runJs(ACCOUNT_RETRY_SCRIPT) { retryDecoded ->
                        val clicked = try {
                            JSONObject(retryDecoded).optBoolean("clicked")
                        } catch (e: Exception) {
                            false
                        }
                        AppLog.log(
                            if (clicked) {
                                "계정 변경 오류 · 다시 시도 클릭 $retryNo/3"
                            } else {
                                "계정 변경 오류 · 다시 시도 버튼 없음 $retryNo/3"
                            }
                        )
                    }
                }
                // 다시 시도를 다 써도 응답이 없으면 900초를 기다리지 않고
                // 한도 때처럼 다음 제공자로 넘어가 다시 보냅니다.
                val accountRetryExhausted = accountChanged && !isNew &&
                    accountRetryCount >= 3 &&
                    attempt - lastAccountRetryAttempt >= 30
                val limitHit = result.optBoolean("limitHit")
                // 응답 블록이 안 잡혀 120초 넘게 빈 응답이면
                // 900초를 기다리지 않고 다음 제공자로 넘어갑니다.
                // DeepSeek는 180초 새로고침을 먼저 해 볼 수 있게 240초까지
                // 기다립니다. 120초에 바로 넘어가면 새로고침 코드에 영원히
                // 닿지 못했습니다.
                val noResponseLimit =
                    if (currentProvider == "deepseek") 240 else 120
                val noResponse = attempt >= noResponseLimit &&
                    !generating && !isNew
                // 한도 문구는 작업 지시·옛 응답에도 들어 있을 수 있어,
                // 생성중일 때는 한도로 보지 않습니다. 진짜 한도면
                // 생성중 표시가 꺼진 채 응답이 없습니다.
                if (((limitHit && attempt >= 10 && !generating) ||
                        accountRetryExhausted || noResponse) && !isNew
                ) {
                    if (limitHit && currentProvider == "deepseek") {
                        settings.deepseekLimitedDate = today()
                    }
                    // 현재 제공자 다음 순서로 넘어갑니다. 이미 한도가 확인된 곳과
                    // 오늘 한도인 DeepSeek로는 되돌아가지 않습니다. 예전 코드는
                    // Gemini·ChatGPT 한도 때 무조건 DeepSeek로 돌아가, 양쪽 다
                    // 한도면 서로 오가기만 하고 ChatGPT 차례가 오지 않았습니다.
                    // 60분 쿨다운은 실제 한도가 확인됐을 때만 겁니다.
                    // 무응답·계정 오류까지 한도로 기록하면, 응답 블록을
                    // 못 잡은 것뿐인데도 그 제공자를 한 시간 동안 수동
                    // 선택까지 포함해 못 쓰게 막아 버립니다.
                    if (limitHit) {
                        limitTriedProviders[currentProvider] =
                            System.currentTimeMillis()
                    } else {
                        noResponseTriedProviders.add(currentProvider)
                    }
                    // Perplexity에서 시작했어도 다음은 ChatGPT 차례입니다.
                    // 자동 전환 후보에서만 Perplexity를 뺍니다.
                    val start = PROVIDERS.indexOf(currentProvider)
                        .coerceAtLeast(0)
                    val nextProvider = (1..PROVIDERS.size)
                        .map { PROVIDERS[(start + it) % PROVIDERS.size] }
                        .firstOrNull { candidate ->
                            candidate != "perplexity" &&
                                !isLimitCooling(candidate) &&
                                candidate !in noResponseTriedProviders &&
                                !(candidate == "deepseek" &&
                                    settings.deepseekLimitedDate == today())
                        }
                    val reason = when {
                        noResponse && !limitHit -> "무응답"
                        accountRetryExhausted && !limitHit -> "계정 변경 오류"
                        else -> "한도"
                    }
                    if (nextProvider == null) {
                        AppLog.log("모든 제공자 $reason · 에이전트를 멈춥니다")
                        finishAgent(
                            "모든 제공자 $reason 도달",
                            if (transcript.isNotEmpty()) saveTranscript() else null
                        )
                        handlePendingBlocks()
                        return@runJs
                    }
                    AppLog.log(
                        "${providerLabel(currentProvider)} $reason 감지 · " +
                            "${providerLabel(nextProvider)}부터 돌아갑니다"
                    )
                    status("$reason 감지 · ${providerLabel(nextProvider)}로 전환해 다시 보냅니다")
                    toast("$reason 도달 · ${providerLabel(nextProvider)}로 전환합니다")
                    agentStartProvider = nextProvider
                    switchProvider(
                        nextProvider,
                        freshChat = nextProvider == "gemini" ||
                            nextProvider == "chatgpt"
                    ) {
                        baselineText = ""
                        baselineCount = 0
                        sawGenerating = false
                        lastCaptured = ""
                        stableCount = 0
                        submitPrompt(lastAgentPrompt, isAgent = true)
                        val chain = ++pollSeq
                        uiHandler.postDelayed({ pollResponse(0, chain) }, 1800)
                    }
                    return@runJs
                }

                if (isNew && text == lastCaptured) {
                    stableCount++
                } else {
                    stableCount = 0
                }
                lastCaptured = text

                // DONE은 마지막 줄 단독일 때만 완료로 봅니다. 설명 문장 속
                // DONE 언급까지 완료로 보면 생성 중인 조각을 받아 버립니다.
                val hasDone = isDoneText(text)
                val waitedEnough = attempt >= 20 || hasDone
                // 생성중 표시가 안 꺼져도 내용이 오래 그대로면 완료로 봅니다.
                val meaningful = text.length >= 80 || hasDone ||
                    text.contains("PATCH:") || text.contains("FILE:")
                // 80자 미만 짧은 완료 응답(거부·질문 등)은 meaningful이
                // 영원히 false라 900초를 다 기다렸습니다. 생성중이 아니고
                // 30초 안정됐으면 짧아도 완료로 봅니다.
                val stableDone = stableCount >= 6 &&
                    (!generating || stableCount >= 30 || hasDone) &&
                    (meaningful || (!generating && stableCount >= 30))
                if (isNew && stableDone && waitedEnough) {
                    onAgentResponse(text)
                } else {
                    if ((attempt + 1) % 15 == 0) {
                        AppLog.log(
                            "응답 대기 중 · ${attempt + 1}초 · 받은 글자 ${if (isNew) text.length else 0} · " +
                                "응답블록 ${result.optInt("count")}개 · 생성중=$generating"
                        )
                    }
                    if ((attempt + 1) % 60 == 0) {
                        logPageState("대기 ${attempt + 1}초")
                    }
                    if (currentProvider != "deepseek" && (attempt + 1) % 10 == 0) {
                        dismissGeminiDialogs()
                    }
                    if (attempt >= 180 && !isNew && !reloadedWhileWaiting &&
                        currentProvider == "deepseek") {
                        reloadedWhileWaiting = true
                        AppLog.log("응답이 없어 페이지를 새로고침합니다")
                        binding.webView.reload()
                    }
                    status("에이전트 응답 대기 · ${attempt + 1}s")
                    uiHandler.postDelayed({ pollResponse(attempt + 1, chain) }, 1000)
                }
            } catch (e: Exception) {
                Log.e(TAG, "poll parse failed", e)
                status("응답 읽기 실패 · 재시도")
                uiHandler.postDelayed({ pollResponse(attempt + 1, chain) }, 1000)
            }
        }
    }

    private fun onAgentResponse(text: String) {
        agentTurn++
        lastResponseText = text
        transcript.append("\n\n## Turn ").append(agentTurn).append("\n\n").append(text)

        for (block in FileBlockParser.parseFiles(text)) {
            val prev = pendingFiles[block.path]
            pendingFiles[block.path] = when {
                prev == null -> block
                prev.content.startsWith(FileBlockParser.PATCH_MARKER) &&
                    block.content.startsWith(FileBlockParser.PATCH_MARKER) ->
                    FileBlockParser.FileBlock(
                        block.path,
                        FileBlockParser.mergePatchContent(
                            prev.content, block.content
                        )
                    )
                !prev.content.startsWith(FileBlockParser.PATCH_MARKER) &&
                    block.content.startsWith(FileBlockParser.PATCH_MARKER) ->
                    // 전체 파일을 받은 뒤 온 PATCH는 그 파일에 적용합니다.
                    // 예전에는 PATCH가 전체 내용을 덮어써 사라졌습니다.
                    // 3단계 퍼지 매칭(정확 → 줄 끝 공백 → 들여쓰기)을 씁니다.
                    FileBlockParser.FileBlock(
                        block.path,
                        FileBlockParser.applyPatchAuto(
                            prev.content, block.content
                        )
                    )
                else -> block
            }
        }
        // 앱이 중간에 죽어도 받은 응답을 복원할 수 있게 턴마다 저장합니다.
        try {
            saveTranscript()
        } catch (e: Exception) {
            Log.e(TAG, "save transcript failed", e)
        }
        pendingCmds.addAll(FileBlockParser.parseCmds(text))

        val done = isDoneText(text)
        AppLog.log(
            "${providerLabel(currentProvider)} 응답 ${agentTurn}턴 수신 · ${text.length}자 · " +
                "파일 ${pendingFiles.size}개 · 명령 ${pendingCmds.size}개 · DONE=$done"
        )
        AppLog.log(
            "응답 형식 진단 · FILE표시 ${text.split("===FILE:").size - 1}개 · " +
                "END표시 ${text.split("===END===").size - 1}개 · " +
                "코드펜스 ${text.split("```").size - 1}개"
        )
        val fileMarkerIndex = text.indexOf("===FILE:")
        if (fileMarkerIndex >= 0 && pendingFiles.isEmpty()) {
            val snippet = text.substring(
                fileMarkerIndex,
                minOf(text.length, fileMarkerIndex + 160)
            ).replace("\n", " / ")
            AppLog.log("FILE 표시 주변 원문: $snippet")
        }

        val questionOnly = listOf("찾아", "방법", "설명", "왜", "어떻게", "알려줘")
            .any { agentInstruction.contains(it) } &&
            !listOf("해줘", "수정", "추가", "고쳐", "만들어")
                .any { agentInstruction.contains(it) }
        if (pendingFiles.isEmpty() && agentTurn < MAX_AGENT_TURNS &&
            !questionOnly && (done || pendingCmds.isNotEmpty())
        ) {
            pendingCmds.clear()
            correctionNeeded = true
            AppLog.log("파일이 없어 형식 교정을 요청합니다")
            status("파일 형식 재요청 · ${agentTurn}/$MAX_AGENT_TURNS")
            sendAgentTurn()
        } else if (!done && agentTurn < MAX_AGENT_TURNS) {
            status("다음 단계 요청 · ${agentTurn}/$MAX_AGENT_TURNS · 파일 ${pendingFiles.size}개")
            sendAgentTurn()
        } else {
            val file = saveTranscript()
            finishAgent("에이전트 완료 · ${agentTurn}턴 · 파일 ${pendingFiles.size}개", file)
            handlePendingBlocks()
        }
    }

    private fun saveTranscript(): File {
        val dir = File(getExternalFilesDir(null), "agent_outputs").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val file = File(dir, "agent_$stamp.md")
        file.writeText("# Task\n\n$currentTask\n\n# Transcript\n$transcript\n")
        return file
    }

    private fun finishAgent(message: String, file: File?) {
        agentRunning = false
        agentSeq++
        pollSeq++
        submitSeq++
        switchSeq++
        sourceFetchJob = null
        pendingProviderSend = null
        updateBackgroundWork()
        AgentService.notifyDone(this, "에이전트 완료", message)
        binding.agentButton.isEnabled = true
        binding.stopButton.visibility = View.GONE
        status(if (file != null) "$message · ${file.name}" else message)
    }

    private fun stopAgent(reason: String) {
        if (!agentRunning) return
        agentRunning = false
        agentSeq++
        pollSeq++
        submitSeq++
        switchSeq++
        sourceFetchJob?.cancel()
        sourceFetchJob = null
        // 중지 뒤 페이지 로드가 끝나도 프롬프트가 전송되지 않게 합니다.
        pendingProviderSend = null
        updateBackgroundWork()
        binding.agentButton.isEnabled = true
        binding.stopButton.visibility = View.GONE

        if (transcript.isNotEmpty()) {
            val file = saveTranscript()
            status("에이전트 중지 · 부분 저장 ${file.name}")
        } else {
            status("에이전트 중지 · $reason")
        }
        handlePendingBlocks()
    }

    // ---------- 파일/명령 적용 ----------

    private fun manualPush() {
        if (agentRunning) {
            toast("에이전트 실행 중에는 수동 push를 할 수 없습니다.")
            return
        }
        pendingFiles.clear()
        pendingCmds.clear()

        fun collect(text: String): Boolean {
            pendingFiles.clear()
            pendingCmds.clear()
            for (block in FileBlockParser.parseFiles(text)) {
                pendingFiles[block.path] = block
            }
            pendingCmds.addAll(FileBlockParser.parseCmds(text))
            return pendingFiles.isNotEmpty() || pendingCmds.isNotEmpty()
        }

        if (lastResponseText.isNotBlank() && collect(lastResponseText)) {
            handlePendingBlocks()
            return
        }

        // 앱 재시작 후에도 저장 기록에서 파일을 건질 수 있게 합니다.
        // 빈 기록이 최신일 수 있어 파일이 나오는 기록까지 거슬러 봅니다.
        val dir = File(getExternalFilesDir(null), "agent_outputs")
        val transcripts = dir.listFiles()
            ?.filter { it.name.endsWith(".md") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        for (file in transcripts) {
            val text = file.readText()
            if (collect(text)) {
                lastResponseText = text
                AppLog.log("저장된 기록에서 응답 복원 · ${file.name} · 파일 ${pendingFiles.size}개")
                handlePendingBlocks()
                return
            }
        }
        toast("응답에서 파일/명령 블록을 찾지 못했습니다.")
    }

    private fun handlePendingBlocks() {
        if (pendingFiles.isEmpty() && pendingCmds.isEmpty()) return

        // 저장소에 워크플로 등 빌드 파일이 없으면 자동으로 채워 넣습니다.
        if (pendingFiles.isNotEmpty() && settings.token.isNotBlank() &&
            settings.owner.isNotBlank() && settings.repo.isNotBlank()
        ) {
            val client = GitHubClient(settings.token)
            val owner = settings.owner
            val repo = settings.repo
            val branch = settings.branch
            status("빌드 설정 확인 중 · $owner/$repo")
            bg {
                for (scaffold in ProjectTemplate.scaffoldFiles(repo)) {
                    if (!pendingFiles.containsKey(scaffold.path) &&
                        client.fileExists(owner, repo, scaffold.path, branch) == false
                    ) {
                        pendingFiles[scaffold.path] = scaffold
                        AppLog.log("빌드 설정 자동 추가 · ${scaffold.path}")
                    }
                }
                ui { showPendingDialog() }
            }
            return
        }
        showPendingDialog()
    }

    private fun showPendingDialog() {
        val files = pendingFiles.values.toList()
        val cmds = pendingCmds.toList()
        if (files.isEmpty() && cmds.isEmpty()) return

        val message = StringBuilder()
        if (files.isNotEmpty()) {
            message.append("파일 ${files.size}개를 ${settings.repoLabel()}에 push할까요?\n\n")
            for (file in files) {
                message.append("• ${file.path} (${file.content.length}자)\n")
            }
        }
        if (cmds.isNotEmpty()) {
            if (message.isNotEmpty()) message.append("\n")
            message.append("Termux 명령 ${cmds.size}개:\n")
            for (cmd in cmds) {
                message.append("• ${cmd.command.lineSequence().firstOrNull() ?: ""}\n")
            }
        }

        val builder = AlertDialog.Builder(this)
            .setTitle("적용 확인")
            .setMessage(message.toString().trim())
            .setNegativeButton("취소") { _, _ ->
                status("적용 취소됨")
            }

        if (files.isNotEmpty()) {
            builder.setPositiveButton("push하고 빌드") { _, _ ->
                if (ensureSettings()) pushFiles(files, thenBuild = true)
            }
            builder.setNeutralButton(if (cmds.isNotEmpty()) "명령만 실행" else "push만") { _, _ ->
                if (cmds.isNotEmpty()) runPendingCmds(cmds)
                else if (ensureSettings()) pushFiles(files, thenBuild = false)
            }
        } else {
            builder.setPositiveButton("명령 실행") { _, _ ->
                runPendingCmds(cmds)
            }
        }
        builder.show()
    }

    private fun ensureSettings(): Boolean {
        if (settings.isReady()) return true
        toast("GitHub 설정을 먼저 입력하세요.")
        showSettingsDialog()
        return false
    }

    private fun extractVersionCode(gradleText: String): Int? {
        return Regex("""versionCode\s*=\s*(\d+)""")
            .find(gradleText)?.groupValues?.get(1)?.toIntOrNull()
    }

    /**
     * [content]의 버전을 [remoteGradle] 기준 다음 버전으로 올립니다.
     * versionCode는 원격 값 +1, versionName은 원격 값에서 0.01 올립니다.
     */
    private fun bumpVersion(content: String, remoteGradle: String): String? {
        val remoteCode = extractVersionCode(remoteGradle) ?: return null
        var result = Regex("""(versionCode\s*=\s*)\d+""")
            .replace(content) { it.groupValues[1] + (remoteCode + 1) }
        val remoteName = Regex("""versionName\s*=\s*"(\d+)\.(\d+)"""")
            .find(remoteGradle)
        if (remoteName != null) {
            val major = remoteName.groupValues[1].toInt()
            val minor = remoteName.groupValues[2].toInt() + 1
            val newName = if (minor >= 100) {
                "${major + 1}.00"
            } else {
                "$major.${minor.toString().padStart(2, '0')}"
            }
            result = Regex("""(versionName\s*=\s*")\d+\.\d+(")""")
                .replace(result) {
                    it.groupValues[1] + newName + it.groupValues[2]
                }
        }
        return result
    }

    /** DONE은 응답 마지막 비어 있지 않은 줄이 단독 DONE일 때만 인정합니다. */
    private fun isDoneText(text: String): Boolean =
        text.lines().lastOrNull { it.isNotBlank() }
            ?.trim()?.equals("DONE", ignoreCase = true) == true

    /**
     * FILE/PATCH/END 블록 마커나 찾기/바꾸기 구분선이 본문에 섞였는지 봅니다.
     * DSA 자기 프롬프트 템플릿 줄은 자기 자신을 수정할 때 정당하게 들어갈 수
     * 있어 정확히 그 줄만 허용합니다.
     */
    private fun containsBlockMarker(
        content: String,
        currentContent: String? = null
    ): Boolean {
        val allowed = setOf(
            "===FILE: 저장소 기준 상대 경로===",
            "===PATCH: 저장소 기준 상대 경로===",
            "===END==="
        )
        // 찾기/바꾸기 구분선은 DSA 프롬프트 템플릿 안에 있을 때만 정당합니다.
        val isPromptTemplate =
            content.contains("===PATCH: 저장소 기준 상대 경로===")
        // 현재 파일에 이미 있는 줄은 그 파일을 고치는 정당한 내용입니다.
        // 예전에는 formatRules 일부만 담은 PATCH(템플릿 헤더 없이
        // ---찾기---만 포함)를 혼입으로 오인해 거부했습니다.
        val existingLines = currentContent?.lines()
            ?.map { it.trim() }?.toSet().orEmpty()
        // 파서가 받는 공백 변형(=== FILE: 경로 ===)까지 검사합니다.
        // 예전 정규식은 공백 변형을 놓쳐 혼입이 그대로 push됐습니다.
        val marker = Regex("^={1,3}\\s*(FILE|PATCH|END)\\s*[:=]|^---END={1,3}")
        return content.lines().any { line ->
            val trimmed = line.trim()
            trimmed !in allowed && trimmed !in existingLines &&
                (marker.containsMatchIn(trimmed) ||
                    ((trimmed == "---찾기---" || trimmed == "---바꾸기---") &&
                        !isPromptTemplate))
        }
    }

    private fun pushFiles(
        files: List<FileBlockParser.FileBlock>,
        thenBuild: Boolean,
        onDone: (() -> Unit)? = null
    ) {
        val owner = settings.owner
        val repo = settings.repo
        val branch = settings.branch
        val client = GitHubClient(settings.token)

        status("push 시작 · $owner/$repo · 파일 ${files.size}개")
        bg {
            // PATCH 블록은 현재 파일에 적용해 전체 내용으로 바꿉니다.
            val resolved = mutableListOf<FileBlockParser.FileBlock>()
            var patchFailed = 0
            for (file in files) {
                if (!file.content.startsWith(FileBlockParser.PATCH_MARKER)) {
                    // v2.47 가드는 .kt PATCH 교체부만 봐서, 같은 마커 오염이
                    // FILE 블록이나 .kts/.xml PATCH로 오면 그대로 push됐습니다.
                    val existing = client.fetchFileContent(
                        owner, repo, file.path, branch
                    )
                    if (containsBlockMarker(file.content, existing)) {
                        AppLog.log("FILE 거부 · 블록 마커 섞임 · ${file.path}")
                        patchFailed++
                        continue
                    }
                    resolved.add(file)
                    continue
                }
                var current = client.fetchFileContent(owner, repo, file.path, branch)
                val originalCurrent = current
                if (current == null) {
                    AppLog.log("PATCH 실패 · 현재 파일 없음 · ${file.path}")
                    patchFailed++
                    continue
                }
                var applied = 0
                for (part in file.content.split("\u0001")) {
                    val body = part.removePrefix(FileBlockParser.PATCH_MARKER)
                    val sep = body.indexOf("\u0000")
                    if (sep < 0) continue
                    val find = body.substring(0, sep)
                    val replace = body.substring(sep + 1)
                    // 현재 파일에 이미 있는 서명·의존성 문구는 그 파일의
                    // 정당한 내용입니다(ProjectTemplate 템플릿 등).
                    // 예전에는 그런 파일을 PATCH할 때마다 거부했습니다.
                    val otherFileContent = file.path.endsWith(".kt") &&
                        ((replace.contains("signingConfigs") &&
                            originalCurrent?.contains("signingConfigs") != true) ||
                            (replace.contains("implementation(\"") &&
                                originalCurrent?.contains("implementation(\"") != true))
                    if (containsBlockMarker(replace, originalCurrent) ||
                        otherFileContent
                    ) {
                        AppLog.log("PATCH 거부 · 다른 파일 내용 섞임 · ${file.path}")
                        patchFailed++
                        continue
                    }
                    // 3단계 퍼지 매칭: 정확 → 줄 끝 공백 무시 → 들여쓰기 무시.
                    // 2·3단계는 전체 파일에서 유일하게 1곳일 때만 적용합니다.
                    val outcome = FileBlockParser.applyPatchSmart(
                        current!!, find, replace
                    )
                    if (outcome.applied) {
                        current = outcome.content
                        applied++
                        when (outcome.matchType) {
                            FileBlockParser.PatchMatchType.TRAILING_WHITESPACE ->
                                AppLog.log("PATCH 줄 끝 공백 무시 적용 · ${file.path}")
                            FileBlockParser.PatchMatchType.TRIMMED_INDENT ->
                                AppLog.log("PATCH 공백 무시 적용 · ${file.path}")
                            else -> Unit
                        }
                    } else {
                        val findHead = find.lines()
                            .map { it.trim() }
                            .firstOrNull { it.isNotEmpty() }
                            ?.take(80) ?: ""
                        AppLog.log(
                            "PATCH 찾기 실패 · ${file.path} · 찾기 첫 줄: $findHead"
                        )
                        patchFailed++
                    }
                }
                if (applied > 0) {
                    AppLog.log("PATCH 적용 · ${file.path} · ${applied}곳")
                    resolved.add(
                        FileBlockParser.FileBlock(file.path, current!!)
                    )
                }
            }
            if (patchFailed > 0) {
                AppLog.log("PATCH 실패 ${patchFailed}곳 · push 중단")
                ui {
                    status("PATCH 실패 ${patchFailed}곳 · push 중단")
                    AlertDialog.Builder(this)
                        .setTitle("PATCH 실패")
                        .setMessage("찾기 부분이 현재 파일과 맞지 않아 push를 중단했습니다. 로그를 확인하세요.")
                        .setPositiveButton("확인", null)
                        .show()
                }
                return@bg
            }
            // 제공자가 PATCH만 주고 버전 파일을 빠뜨리거나 옛 버전을 그대로
            // 주면, 같은 버전으로 빌드돼 새 APK인지 구분이 안 됩니다.
            // 앱 코드를 건드렸으면 버전을 여기서 직접 올립니다.
            val gradlePath = "app/build.gradle.kts"
            if (resolved.any { it.path.startsWith("app/src/") }) {
                val remoteGradle =
                    client.fetchFileContent(owner, repo, gradlePath, branch)
                val remoteCode = remoteGradle?.let { extractVersionCode(it) }
                if (remoteGradle != null && remoteCode != null) {
                    val idx = resolved.indexOfFirst { it.path == gradlePath }
                    if (idx >= 0) {
                        val providedCode =
                            extractVersionCode(resolved[idx].content)
                        val providedName = Regex(
                            """versionName\s*=\s*"([^"]+)""""
                        ).find(resolved[idx].content)?.groupValues?.get(1)
                        val remoteName = Regex(
                            """versionName\s*=\s*"([^"]+)""""
                        ).find(remoteGradle)?.groupValues?.get(1)
                        if (providedCode == null || providedCode <= remoteCode ||
                            (remoteName != null && providedName == remoteName)
                        ) {
                            bumpVersion(resolved[idx].content, remoteGradle)
                                ?.let { bumped ->
                                    resolved[idx] = FileBlockParser.FileBlock(
                                        gradlePath, bumped
                                    )
                                    AppLog.log(
                                        "버전 자동 올림 · versionCode " +
                                            "${remoteCode + 1}"
                                    )
                                }
                        }
                    } else {
                        bumpVersion(remoteGradle, remoteGradle)?.let { bumped ->
                            resolved.add(
                                FileBlockParser.FileBlock(gradlePath, bumped)
                            )
                            AppLog.log(
                                "버전 파일 자동 추가 · versionCode " +
                                    "${remoteCode + 1}"
                            )
                        }
                    }
                } else {
                    AppLog.log("버전 파일 조회 실패 · 버전 올림 없이 push합니다")
                }
            }
            val files = resolved
            // 커밋 하나로 묶어 push해 Actions 빌드가 마지막 1개만 돌게 합니다.
            val result = client.putFiles(
                owner, repo, branch,
                files.map { it.path to it.content.toByteArray(Charsets.UTF_8) },
                "DSA: update ${files.size} files"
            )
            val lastCommitSha = result.commitSha
            val errors = mutableListOf<String>()
            if (result.ok) {
                for (file in files) {
                    AppLog.log("push OK · ${file.path} · ${lastCommitSha?.take(7) ?: ""}")
                }
            } else {
                errors.add(result.error ?: "push 실패")
                AppLog.log("push 실패: ${result.error}")
            }

            ui {
                if (errors.isNotEmpty()) {
                    status("push 실패 ${errors.size}개")
                    AlertDialog.Builder(this)
                        .setTitle("push 실패")
                        .setMessage(errors.joinToString("\n\n"))
                        .setPositiveButton("확인", null)
                        .show()
                } else {
                    status("push 완료 · 파일 ${files.size}개")
                    toast("push 완료")
                    onDone?.invoke()
                    if (thenBuild) pollBuild(lastCommitSha)
                }
            }
        }
    }

    // ---------- 빌드 ----------

    private fun checkBuildManually() {
        if (!ensureSettings()) return
        val client = GitHubClient(settings.token)
        status("빌드 상태 확인 중")
        bg {
            val run = client.latestRun(settings.owner, settings.repo, settings.branch)
            ui {
                if (run == null) {
                    status("빌드 기록 없음")
                    toast("빌드 기록이 없습니다. 먼저 push하세요.")
                } else if (run.status != "completed") {
                    status("빌드 진행 중 · ${run.status}")
                    pollBuild(run.headSha)
                } else if (run.conclusion == "success") {
                    status("빌드 성공 · APK 받는 중")
                    downloadAndInstall(run.id)
                } else {
                    status("빌드 실패 · ${run.conclusion}")
                    handleBuildFailure(run.id)
                }
            }
        }
    }

    private fun pollBuild(commitSha: String?) {
        if (pollingBuild) {
            // 이전 빌드를 보는 중에 새 push가 오면 버리지 않고 이어서
            // 확인합니다. 예전에는 새 빌드 확인이 통째로 사라졌습니다.
            if (commitSha != null) pendingBuildCommit = commitSha
            toast("이미 빌드를 확인 중입니다. 끝나면 이어서 확인합니다.")
            return
        }
        pollingBuild = true
        updateBackgroundWork()
        val client = GitHubClient(settings.token)
        status("빌드 시작 대기 중")

        bg {
            var finished = false
            for (attempt in 0 until 48) {
                delay(if (attempt == 0) 10000 else 15000)
                if (!pollingBuild) break

                // 최신 실행만 보면 그 사이 새 push가 있을 때 옛 커밋
                // 빌드가 끝나도 영원히 못 찾습니다. 커밋으로 찾습니다.
                val run = if (commitSha != null) {
                    client.runForCommit(
                        settings.owner, settings.repo, settings.branch,
                        commitSha
                    )
                } else {
                    client.latestRun(
                        settings.owner, settings.repo, settings.branch
                    )
                }
                if (run == null) {
                    status("빌드 기록 대기 · ${attempt + 1}")
                    continue
                }

                status("빌드 ${run.status} · ${run.htmlUrl}")
                if (run.status == "completed") {
                    finished = true
                    pollingBuild = false
                    updateBackgroundWork()
                    ui {
                        if (run.conclusion == "success") {
                            status("빌드 성공 · APK 받는 중")
                            toast("빌드 성공")
                            AgentService.notifyDone(this, "빌드 성공", "APK를 받아 설치 화면을 엽니다")
                            downloadAndInstall(run.id)
                        } else {
                            status("빌드 실패 · ${run.conclusion}")
                            AgentService.notifyDone(this, "빌드 실패", "앱에서 오류 로그를 확인하세요")
                            handleBuildFailure(run.id)
                        }
                    }
                    break
                }
            }
            if (!finished && pollingBuild) {
                pollingBuild = false
                updateBackgroundWork()
                status("빌드 확인 시간 초과 · 빌드·APK 버튼으로 다시 확인하세요")
            }
            val nextCommit = pendingBuildCommit
            pendingBuildCommit = null
            if (nextCommit != null && nextCommit != commitSha) {
                ui { pollBuild(nextCommit) }
            }
        }
    }

    private fun downloadAndInstall(runId: Long) {
        val client = GitHubClient(settings.token)
        bg {
            val artifacts = client.listArtifacts(settings.owner, settings.repo, runId)
            val artifact = artifacts.firstOrNull { it.name.contains("debug", true) }
                ?: artifacts.firstOrNull()
            if (artifact == null) {
                ui {
                    status("아티팩트 없음")
                    toast("빌드 아티팩트를 찾지 못했습니다.")
                }
                return@bg
            }

            val dir = File(getExternalFilesDir(null), "downloads").apply { mkdirs() }
            val zipFile = File(dir, "artifact_$runId.zip")
            AppLog.log("아티팩트 다운로드 · ${artifact.name} · ${artifact.sizeBytes} bytes")
            status("APK 다운로드 중 · ${artifact.name}")
            if (!client.downloadToFile(artifact.archiveDownloadUrl, zipFile)) {
                ui {
                    status("APK 다운로드 실패")
                    toast("APK 다운로드에 실패했습니다.")
                }
                return@bg
            }

            val apk = extractApkFromZip(zipFile, dir)
            ui {
                if (apk == null) {
                    status("APK 추출 실패")
                    toast("아티팩트에서 APK를 찾지 못했습니다.")
                } else {
                    status("APK 준비 완료 · ${apk.name} (${apk.length()} bytes)")
                    AlertDialog.Builder(this)
                        .setTitle("설치할까요?")
                        .setMessage("${apk.name}\n${apk.length()} bytes\n${apk.absolutePath}")
                        .setPositiveButton("설치") { _, _ -> installApk(apk) }
                        .setNegativeButton("나중에", null)
                        .show()
                }
            }
        }
    }

    private fun handleBuildFailure(runId: Long) {
        val client = GitHubClient(settings.token)
        bg {
            val dir = File(getExternalFilesDir(null), "downloads").apply { mkdirs() }
            val zipFile = File(dir, "logs_$runId.zip")
            val tail = if (client.downloadRunLogs(settings.owner, settings.repo, runId, zipFile)) {
                extractLogTail(zipFile)
            } else {
                "(로그를 받지 못했습니다)"
            }

            ui {
                val scroll = ScrollView(this)
                val textView = TextView(this).apply {
                    text = tail.takeLast(6000)
                    textSize = 11f
                    val pad = (16 * resources.displayMetrics.density).toInt()
                    setPadding(pad, pad, pad, pad)
                }
                scroll.addView(textView)

                AlertDialog.Builder(this)
                    .setTitle("빌드 실패")
                    .setView(scroll)
                    .setPositiveButton("DeepSeek 수정 요청") { _, _ ->
                        requestFix(tail)
                    }
                    .setNegativeButton("닫기", null)
                    .show()
            }
        }
    }

    private fun requestFix(logTail: String) {
        buildFixAttempts++
        if (buildFixAttempts > MAX_FIX_ATTEMPTS) {
            toast("자동 수정 시도 한도(${MAX_FIX_ATTEMPTS}회)를 넘었습니다.")
            status("자동 수정 중단 · 직접 확인 필요")
            return
        }

        val instruction = """
            GitHub Actions 빌드가 실패했어. 아래 오류 로그를 보고 원인을 고쳐줘.
            큰 파일은 PATCH 형식으로, 작은 파일은 전체 내용으로 출력해.

            오류 로그:
            $logTail
        """.trimIndent()

        status("DeepSeek에 수정 요청 · ${buildFixAttempts}/$MAX_FIX_ATTEMPTS")
        startAgent(instruction)
    }

    private fun extractApkFromZip(zipFile: File, outDir: File): File? {
        return try {
            ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory && entry.name.endsWith(".apk")) {
                        val out = File(outDir, File(entry.name).name)
                        out.outputStream().use { zis.copyTo(it) }
                        return out
                    }
                    entry = zis.nextEntry
                }
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "extract apk failed", e)
            null
        }
    }

    /**
     * 빌드 로그에서 실제 오류 줄만 골라 전달합니다.
     * 로그 끝부분만 자르면 스택 트레이스만 남고 컴파일 오류가 잘립니다.
     */
    private fun extractLogTail(zipFile: File, maxChars: Int = 2500): String {
        return try {
            val entries = mutableListOf<Pair<String, String>>()
            ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory && entry.name.endsWith(".txt")) {
                        val text = zis.readBytes().toString(Charsets.UTF_8)
                        entries.add(entry.name to text)
                    }
                    entry = zis.nextEntry
                }
            }
            val buildEntries = entries.filter { it.first.contains("build", true) }
            val chosen = if (buildEntries.isNotEmpty()) buildEntries else entries
            val combined = chosen.joinToString("\n") { it.second }

            // GitHub 로그 줄 앞의 타임스탬프 제거
            val lines = combined.lines().map { line ->
                line.replace(Regex("^\\d{4}-\\d{2}-\\d{2}T[\\d:.]+Z\\s*"), "")
            }

            val errorPattern = Regex(
                "e: file:|error:|ERROR:|FAILED|Unresolved reference|AAPT|" +
                    "Execution failed|FAILURE:|What went wrong|Caused by:|" +
                    "does not exist|not found|mismatch|incompatible",
                RegexOption.IGNORE_CASE
            )
            val picked = mutableListOf<String>()
            var contextLeft = 0
            for (line in lines) {
                val isError = errorPattern.containsMatchIn(line)
                if (isError || contextLeft > 0) {
                    if (picked.lastOrNull() != line) picked.add(line)
                    if (line.contains("What went wrong")) contextLeft = 12
                    else if (contextLeft > 0) contextLeft--
                }
            }

            val errorText = picked.joinToString("\n").trim()
            val tail = lines.takeLast(40).joinToString("\n").trim()
            val result = when {
                errorText.isBlank() -> combined.takeLast(maxChars)
                errorText.length >= maxChars -> errorText.take(maxChars)
                else -> errorText + "\n\n--- 로그 끝부분 ---\n" +
                    tail.take(maxChars - errorText.length)
            }
            AppLog.log("빌드 오류 로그 추출 · 오류 ${picked.size}줄 · ${result.length}자")
            result
        } catch (e: Exception) {
            Log.e(TAG, "extract log failed", e)
            "(로그 읽기 실패: ${e.message})"
        }
    }

    private fun installApk(file: File) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: Exception) {
            toast("설치 화면 열기 실패: ${e.message}")
            status("설치 실패 · ${file.absolutePath}")
        }
    }

    // ---------- Termux 명령 ----------

    private fun runPendingCmds(cmds: List<FileBlockParser.CmdBlock>) {
        val script = cmds.joinToString("\n") { it.command }
        runTermuxCommand(script) { exitCode, output ->
            val shown = if (output.isBlank()) "(출력 없음)" else output.takeLast(3000)
            val scroll = ScrollView(this)
            val textView = TextView(this).apply {
                text = "exit $exitCode\n\n$shown"
                textSize = 12f
                val pad = (16 * resources.displayMetrics.density).toInt()
                setPadding(pad, pad, pad, pad)
            }
            scroll.addView(textView)

            AlertDialog.Builder(this)
                .setTitle("Termux 실행 결과")
                .setView(scroll)
                .setPositiveButton("결과를 DeepSeek에 보내기") { _, _ ->
                    val prompt = "Termux 명령 실행 결과야. exit $exitCode\n\n${output.takeLast(4000)}\n\n이어서 진행해줘. 끝나면 마지막 줄에 DONE 이라고 써."
                    submitPrompt(prompt)
                }
                .setNegativeButton("닫기", null)
                .show()
        }
    }

    private fun runTermuxCommand(command: String, onDone: (Int, String) -> Unit) {
        if (!TermuxBridge.isInstalled(this)) {
            toast("Termux 앱이 설치되어 있지 않습니다.")
            status("Termux 브리지 사용 불가")
            return
        }

        // RUN_COMMAND는 위험 권한이라 실행 전에 사용자 승인이 필요합니다.
        if (ContextCompat.checkSelfPermission(this, TERMUX_PERMISSION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            pendingTermux = command to onDone
            status("Termux 실행 권한 요청 중")
            ActivityCompat.requestPermissions(
                this,
                arrayOf(TERMUX_PERMISSION),
                REQUEST_TERMUX_PERMISSION
            )
            return
        }

        if (TermuxBridge.run(this, command)) {
            status("Termux 명령 전송됨")
            uiHandler.postDelayed({ pollTermuxResult(0, onDone) }, 700)
        } else {
            status("Termux 명령 전송 실패")
            showTermuxSetupDialog()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_TERMUX_PERMISSION) return

        val pending = pendingTermux
        pendingTermux = null
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            status("Termux 권한 허용됨")
            if (pending != null) runTermuxCommand(pending.first, pending.second)
        } else {
            status("Termux 권한 거부됨")
            AlertDialog.Builder(this)
                .setTitle("Termux 권한 필요")
                .setMessage(
                    "Termux 명령을 실행하려면 권한 허용이 필요합니다.\n\n" +
                        "다시 Termux 버튼을 눌러 허용하거나, 설정 > 앱 > DSA Native > 권한에서 허용하세요."
                )
                .setPositiveButton("확인", null)
                .show()
        }
    }

    private fun showTermuxSetupDialog() {
        AlertDialog.Builder(this)
            .setTitle("Termux 브리지 설정 필요")
            .setMessage(
                "Termux가 명령을 받지 못했거나 결과를 쓰지 못했습니다.\n\n" +
                    "1. Termux에서 아래 명령을 한 번 실행하세요.\n" +
                    "mkdir -p ~/.termux\n" +
                    "echo 'allow-external-apps=true' >> ~/.termux/termux.properties\n" +
                    "termux-reload-settings\n" +
                    "termux-setup-storage\n\n" +
                    "2. 설정 > 앱 > Termux > 권한에서 파일/모든 파일 접근을 허용하세요.\n" +
                    "3. 설정 > 앱 > Termux > 배터리에서 제한 없음을 선택하세요.\n\n" +
                    "그다음 DSA로 돌아와 다시 시도하세요."
            )
            .setPositiveButton("확인", null)
            .show()
    }

    private fun pollTermuxResult(attempt: Int, onDone: (Int, String) -> Unit) {
        // 명령이 시작됐으면(last.log 생성) 긴 clone 등도 기다립니다.
        // 시작조차 안 됐으면 설정 문제일 가능성이 커 120초에서 끊습니다.
        val limit = if (TermuxBridge.outputStarted(this)) 600 else 120
        if (attempt >= limit) {
            status("Termux 응답 시간 초과")
            AppLog.log("Termux 응답 시간 초과 · 설정 확인 필요")
            showTermuxSetupDialog()
            onDone(-1, "시간 초과")
            return
        }

        val exitCode = TermuxBridge.readExitCode(this)
        if (exitCode == null) {
            status("Termux 실행 대기 · ${attempt + 1}s")
            uiHandler.postDelayed({ pollTermuxResult(attempt + 1, onDone) }, 1000)
            return
        }

        val output = TermuxBridge.readOutput(this).trim()
        AppLog.log("Termux 종료 · exit=$exitCode · 출력 ${output.length}자")
        if (output.isNotBlank()) {
            AppLog.log("Termux 출력: ${output.lineSequence().first().take(120)}")
        }
        status("Termux 종료 코드: $exitCode")
        onDone(exitCode, output)
    }

    // ---------- 설정 / 새 앱 ----------

    private fun showSettingsDialog() {
        val tokenInput = dialogEdit("GitHub 토큰 (repo 권한)", settings.token, password = true)
        val ownerInput = dialogEdit("Owner (예: mdkdw1-ui)", settings.owner)
        val repoInput = dialogEdit("Repo (예: mydeepseek)", settings.repo)
        val branchInput = dialogEdit("Branch", settings.branch)

        val form = dialogForm(
            dialogLabel("GitHub 토큰"), tokenInput,
            dialogLabel("Owner"), ownerInput,
            dialogLabel("Repo"), repoInput,
            dialogLabel("Branch"), branchInput,
            dialogLabel("토큰은 앱 전용 저장소에 보관됩니다. 새 앱 만들기는 저장소 생성 권한이 있는 토큰이 필요합니다.")
        )

        AlertDialog.Builder(this)
            .setTitle("GitHub 설정")
            .setView(form)
            .setPositiveButton("저장") { _, _ ->
                settings.token = tokenInput.text.toString()
                settings.owner = ownerInput.text.toString()
                settings.repo = repoInput.text.toString()
                settings.branch = branchInput.text.toString()
                status("설정 저장됨 · ${settings.repoLabel()} · 토큰 확인 중")
                val client = GitHubClient(settings.token)
                bg {
                    val login = client.validateToken()
                    ui {
                        if (login != null) {
                            status("토큰 확인 완료 · $login · ${settings.repoLabel()}")
                            toast("GitHub 연결 확인: $login")
                        } else {
                            status("토큰 확인 실패 · 권한/값을 확인하세요")
                            toast("토큰 확인 실패")
                        }
                    }
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun showNewAppDialog() {
        if (settings.token.isBlank() || settings.owner.isBlank()) {
            toast("먼저 설정에서 토큰과 Owner를 입력하세요.")
            showSettingsDialog()
            return
        }

        val appNameInput = dialogEdit("앱 이름 (예: 메모장)", "")
        val repoNameInput = dialogEdit("저장소 이름 (영문, 예: test02)", "")
        // test01, test02 ... 순서로 비어 있는 다음 번호를 자동으로 채웁니다.
        val owner = settings.owner
        val client = GitHubClient(settings.token)
        bg {
            var next = 1
            while (next < 100 &&
                client.repoExists(owner, "test%02d".format(next))
            ) {
                next++
            }
            val suggested = "test%02d".format(next)
            ui {
                if (repoNameInput.text.isNullOrBlank()) {
                    repoNameInput.setText(suggested)
                }
            }
        }
        val form = dialogForm(
            dialogLabel("앱 이름"), appNameInput,
            dialogLabel("저장소 이름"), repoNameInput,
            dialogLabel("공개 저장소로 만들고 기본 템플릿을 push한 뒤 빌드합니다.")
        )

        AlertDialog.Builder(this)
            .setTitle("새 앱 만들기")
            .setView(form)
            .setPositiveButton("만들기") { _, _ ->
                val appName = appNameInput.text.toString().trim()
                val repoName = ProjectTemplate.sanitizeRepoName(repoNameInput.text.toString())
                if (appName.isBlank() || repoName.isBlank()) {
                    toast("앱 이름과 저장소 이름을 입력하세요.")
                    return@setPositiveButton
                }
                createNewApp(appName, repoName)
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun createNewApp(appName: String, repoName: String) {
        val client = GitHubClient(settings.token)
        val owner = settings.owner
        status("저장소 생성 중 · $owner/$repoName")

        bg {
            if (client.repoExists(owner, repoName)) {
                ui {
                    status("이미 있는 저장소 · $owner/$repoName")
                    toast("이미 있는 저장소입니다. 설정에서 Repo를 바꿔 사용하세요.")
                }
                return@bg
            }

            val created = client.createRepo(repoName, isPrivate = false, description = "$appName (DSA Native)")
            if (!created) {
                ui {
                    status("저장소 생성 실패 · 토큰 권한 확인")
                    toast("저장소 생성 실패. 토큰 권한을 확인하세요.")
                }
                return@bg
            }

            ui {
                val files = ProjectTemplate.files(appName, repoName)
                AlertDialog.Builder(this)
                    .setTitle("템플릿 push 확인")
                    .setMessage("$owner/$repoName 에 기본 파일 ${files.size}개를 push하고 빌드할까요?\n\n주의: 고정 서명 Secrets가 등록되지 않은 저장소는 서명 불일치 방지를 위해 빌드가 중단됩니다. 새 저장소는 먼저 Muse에게 서명 Secrets 등록을 요청하세요.")
                    .setPositiveButton("push하고 빌드") { _, _ ->
                        // 취소하면 기존 저장소 설정을 건드리지 않습니다.
                        settings.repo = repoName
                        pushFiles(files, thenBuild = true) {
                            linkTermuxRepo(owner, repoName)
                        }
                        toast("빌드 후 작업 지시를 입력하고 에이전트를 실행하세요.")
                    }
                    .setNegativeButton("취소", null)
                    .show()
            }
        }
    }

    /** 새 저장소를 Termux 홈에 clone하고 push까지 되게 연동합니다. */
    private fun linkTermuxRepo(owner: String, repoName: String) {
        if (!TermuxBridge.isInstalled(this)) {
            AppLog.log("Termux가 없어 자동 연동을 건너뜁니다")
            return
        }
        val token = settings.token
        val command = """
            cd ~ && if [ -d "$repoName/.git" ]; then
              cd "$repoName" && git pull --ff-only
            else
              git clone "https://github.com/$owner/$repoName.git" && cd "$repoName"
            fi && git remote set-url origin "https://x-access-token:$token@github.com/$owner/$repoName.git" && git config user.name "$owner" && git config user.email "$owner@users.noreply.github.com" && echo "Termux 연동 완료: ~/$repoName" && git log --oneline -1
        """.trimIndent()
        AppLog.log("Termux 자동 연동 시작 · ~/$repoName")
        runTermuxCommand(command) { code, output ->
            AppLog.log("Termux 연동 종료 코드 $code")
            if (code == 0) {
                toast("Termux 연동 완료 · ~/$repoName")
                status("Termux 연동 완료 · ~/$repoName")
            } else {
                toast("Termux 연동 실패 · 로그 확인")
                status("Termux 연동 실패 · ${output.lineSequence().lastOrNull() ?: ""}")
            }
        }
    }

    // ---------- DeepSeek 웹 조작 ----------

    private fun providerLabel(provider: String = currentProvider): String =
        when (provider) {
            "gemini" -> "Gemini"
            "perplexity" -> "Perplexity"
            "chatgpt" -> "ChatGPT"
            else -> "DeepSeek"
        }

    private fun providerUrl(): String = when (currentProvider) {
        "gemini" -> GEMINI_URL
        "perplexity" -> PERPLEXITY_URL
        "chatgpt" -> CHATGPT_URL
        else -> START_URL
    }

    private fun today(): String =
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.KOREA)
            .format(java.util.Date())

    private fun updateProviderButton() {
        binding.deepThinkButton.text =
            if (currentProvider == "deepseek" && deepThinkOn) {
                "DeepSeek · DeepThink ON"
            } else {
                "${providerLabel()} 사용 중"
            }
    }

    private fun switchProvider(
        provider: String,
        freshChat: Boolean = false,
        after: () -> Unit
    ) {
        if (provider == currentProvider && !freshChat) {
            after()
            return
        }
        currentProvider = provider
        updateProviderButton()
        AppLog.log("제공자 전환 · ${providerLabel()}")
        pendingProviderSend = after
        val seq = ++switchSeq
        binding.webView.loadUrl(providerUrl())
        // 페이지 로드 콜백이 안 와도 진행되게 안전장치. 단, 그 사이
        // 또 전환했으면 옛 타이머가 새 전환의 전송을 앞당기지 않게
        // 세대 번호가 같을 때만 실행합니다.
        uiHandler.postDelayed({
            if (seq == switchSeq) {
                val pending = pendingProviderSend
                if (pending != null) {
                    pendingProviderSend = null
                    pending()
                }
            }
        }, 12000)
    }

    /**
     * 자동 모드: 에이전트 시작 때 선택돼 있던 제공자부터 턴마다 돌아갑니다.
     * 예: Perplexity를 골라 시작하면 Perplexity → ChatGPT → DeepSeek → Gemini 순입니다.
     * DeepSeek 한도가 걸린 날은 DeepSeek만 제외합니다.
     */
    private fun chooseProviderForTurn(turn: Int): String {
        // Perplexity를 직접 골라 시작했으면 첫 턴은 Perplexity로
        // 보냅니다. 예전에는 자동 순환에서 빼는 바람에 수동 선택까지
        // 무시돼 ChatGPT부터 갔습니다. 둘째 턴부터는 자동 순환입니다.
        if (turn == 0 && agentStartProvider == "perplexity" &&
            !isLimitCooling("perplexity")
        ) {
            return "perplexity"
        }
        // 수동 선택이어도 방금 한도가 확인된 곳으로는 다시 보내지 않습니다.
        if (settings.providerMode in PROVIDERS &&
            !isLimitCooling(settings.providerMode)
        ) {
            return settings.providerMode
        }

        val startIndex = PROVIDERS.indexOf(agentStartProvider).coerceAtLeast(0)
        val rotated = PROVIDERS.drop(startIndex) + PROVIDERS.take(startIndex)
        // Perplexity는 쿼리 1,850자 제한이라 소스 든 프롬프트를 못 받습니다.
        // 자동 순환에서는 빼고, 수동 선택했을 때만 씁니다.
        var rotation = rotated.filter { it != "perplexity" }
        if (settings.deepseekLimitedDate == today()) {
            rotation = rotation.filter { it != "deepseek" }
        }
        // 한도 쿨다운 중인 곳은 턴이 바뀌어도 건너뜁니다.
        // 이번 작업에서 무응답·계정 오류였던 곳도 작업 안에서는
        // 다시 고르지 않습니다(60분 쿨다운은 아닙니다).
        val available = rotation.filter {
            !isLimitCooling(it) && it !in noResponseTriedProviders
        }
        if (available.isNotEmpty()) {
            rotation = available
        } else if (rotation.any { !isLimitCooling(it) }) {
            // 전부 무응답 기록에 있으면 기록을 비우고 다시 허용합니다.
            noResponseTriedProviders.clear()
            rotation = rotation.filter { !isLimitCooling(it) }
        }
        if (rotation.isEmpty()) rotation = listOf("gemini")
        // Perplexity 첫 턴 뒤에는 ChatGPT부터 순서대로 돕니다.
        val effectiveTurn =
            if (agentStartProvider == "perplexity" && turn > 0) turn - 1
            else turn
        return rotation[effectiveTurn % rotation.size]
    }

    /** Gemini 첫 실행 안내·동의 팝업을 자동으로 넘깁니다. */
    private fun dismissGeminiDialogs() {
        val script = """
            (function() {
              const labels = /^(계속|계속하기|동의|확인|시작하기|다음|건너뛰기|나중에|닫기|agree|continue|ok|got it|next|skip|start|later|not now|close|dismiss)$/i;
              let clicked = 0;
              document.querySelectorAll('button, [role="button"]').forEach(function(el) {
                const label = (el.innerText || el.getAttribute('aria-label') || '').trim();
                if (labels.test(label) && el.offsetParent !== null) {
                  el.click();
                  clicked++;
                }
              });
              return JSON.stringify({clicked: clicked});
            })();
        """.trimIndent()
        runJs(script) { decoded ->
            try {
                val clicked = JSONObject(decoded).optInt("clicked")
                if (clicked > 0) AppLog.log("${providerLabel()} 팝업 ${clicked}개 자동 닫음")
            } catch (e: Exception) {
                Log.e(TAG, "dismiss dialogs failed", e)
            }
        }
    }

    private fun sendPrompt() {
        if (agentRunning) {
            toast("에이전트 실행 중에는 따로 전송할 수 없습니다.")
            return
        }
        val prompt = binding.promptInput.text?.toString()?.trim().orEmpty()
        if (prompt.isEmpty()) {
            toast("작업 지시를 입력하세요.")
            return
        }
        settings.addRecentInstruction(prompt)

        forceDeepThink(showToast = false)
        binding.webView.postDelayed({ submitPrompt(prompt) }, 350)
    }

    private fun submitPrompt(prompt: String, isAgent: Boolean = false, attempt: Int = 0) {
        val seq = if (attempt == 0) ++submitSeq else submitSeq
        val quoted = JSONObject.quote(prompt)
        val script = """
            (function() {
              const text = $quoted;
              const inputSelectors = [
                '#prompt-textarea',
                'textarea[placeholder*="Ask"]',
                'textarea[placeholder*="질문"]',
                'textarea[name="q"]',
                'div.ProseMirror[contenteditable="true"]',
                'rich-textarea .ql-editor[contenteditable="true"]',
                'textarea',
                'div[contenteditable="true"]',
                '[contenteditable="true"]'
              ];
              let input = null;
              for (const selector of inputSelectors) {
                const candidates = Array.from(document.querySelectorAll(selector));
                input = candidates.find(function(el) {
                  const rect = el.getBoundingClientRect();
                  return rect.width > 0 && rect.height > 0 &&
                    el.offsetParent !== null && !el.disabled;
                }) || null;
                if (input) break;
              }

              if (!input) {
                return JSON.stringify({ok:false, reason:'input-not-found'});
              }

              input.focus();
              const existing = input.tagName === 'TEXTAREA'
                ? input.value : (input.innerText || '');
              const norm = function(t) { return t.replace(/\s+/g, ''); };
              if (existing &&
                  norm(existing).indexOf(norm(text.substring(0, 60))) !== -1) {
                // 재시도 때 프롬프트를 또 넣지 않고 전송만 다시 누릅니다.
                setTimeout(function() {
                  const btns = Array.from(document.querySelectorAll('button'));
                  const send = btns.find(function(b) {
                    return /send|submit|전송|보내기/i.test(
                      (b.getAttribute('aria-label') || '') + (b.className || ''));
                  });
                  if (send && !send.disabled) send.click();
                  input.dispatchEvent(new KeyboardEvent('keydown', {
                    key: 'Enter', code: 'Enter', keyCode: 13, which: 13,
                    bubbles: true
                  }));
                }, 400);
                return JSON.stringify({ok:true, retry:true});
              }

              // execCommand insertText가 React/contenteditable에 가장 확실하게 들어갑니다.
              let inserted = false;
              if (location.hostname.indexOf('chatgpt.com') !== -1 &&
                  input.tagName !== 'TEXTAREA') {
                // ChatGPT 입력창은 나눠 넣으면 React가 다시 그려지며
                // 내용이 사라집니다. 한 번에 넣고 input 이벤트를 보냅니다.
                input.focus();
                input.innerText = text;
                const range = document.createRange();
                range.selectNodeContents(input);
                range.collapse(false);
                const selection = window.getSelection();
                selection.removeAllRanges();
                selection.addRange(range);
                input.dispatchEvent(new InputEvent('input', {
                  bubbles: true, inputType: 'insertText', data: text
                }));
                inserted = true;
              } else {
                try {
                  document.execCommand('selectAll', false, null);
                  inserted = true;
                  for (let i = 0; i < text.length; i += 6000) {
                    if (!document.execCommand(
                          'insertText', false, text.slice(i, i + 6000))) {
                      inserted = false;
                      break;
                    }
                  }
                } catch (e) {
                  inserted = false;
                }
              }
              const current = input.tagName === 'TEXTAREA'
                ? input.value
                : (input.innerText || '');
              if (!inserted || !current || current.indexOf(text.substring(0, 20)) === -1) {
                if (input.tagName === 'TEXTAREA') {
                  const setter = Object.getOwnPropertyDescriptor(
                    window.HTMLTextAreaElement.prototype, 'value'
                  ).set;
                  setter.call(input, text);
                } else {
                  input.innerText = text;
                  const range = document.createRange();
                  range.selectNodeContents(input);
                  range.collapse(false);
                  const selection = window.getSelection();
                  selection.removeAllRanges();
                  selection.addRange(range);
                }
                input.dispatchEvent(new InputEvent('input', {
                  bubbles: true,
                  inputType: 'insertText',
                  data: text
                }));
                input.dispatchEvent(new Event('change', {bubbles:true}));
              }

              function labelOf(el) {
                return (el.getAttribute('aria-label') || '') + ' ' +
                  (el.innerText || '') + ' ' + (el.className || '');
              }

              function findSend() {
                const exact = document.querySelector(
                  '#composer-submit-button, button[data-testid="send-button"], ' +
                  'button[data-testid="submit-button"], button[type="submit"], ' +
                  'button.send-button, button[aria-label*="보내기"], ' +
                  'button[aria-label*="전송"], button[aria-label*="Send"]'
                );
                if (exact && !exact.disabled &&
                    exact.getAttribute('aria-disabled') !== 'true' &&
                    exact.offsetParent !== null) {
                  return exact;
                }

                const all = Array.from(
                  document.querySelectorAll('button, [role="button"]')
                );
                const byLabel = all.find(function(el) {
                  return /send|submit|ask|发送|전송|보내기|제출|질문하기/i.test(labelOf(el))
                    && !/공유|share|내보내기|export|더보기|more|옵션|options|메뉴|menu/i.test(labelOf(el))
                    && !el.disabled
                    && el.getAttribute('aria-disabled') !== 'true'
                    && el.offsetParent !== null;
                });
                if (byLabel) return byLabel;

                // 입력창 주변에서 토글류를 제외한 마지막 클릭 요소가 보통 전송 버튼
                let node = input;
                for (let depth = 0; depth < 6 && node; depth++) {
                  node = node.parentElement;
                  if (!node) break;
                  const clickables = Array.from(
                    node.querySelectorAll('button, [role="button"]')
                  ).filter(function(el) {
                    return !/deepthink|深度思考|search|搜索|联网|attach|附件|upload|stop|중지|停止|마이크|mic|도구|tools|모델|model|공유|share|내보내기|export|더보기|more|옵션|options|메뉴|menu|대화/i.test(labelOf(el))
                      && !el.disabled
                      && el.getAttribute('aria-disabled') !== 'true'
                      && el.offsetParent !== null;
                  });
                  if (clickables.length > 0) {
                    return clickables[clickables.length - 1];
                  }
                }
                return null;
              }

              // 대화 공유 같은 메뉴가 열려 있으면 먼저 닫습니다.
              document.dispatchEvent(new KeyboardEvent('keydown', {
                key: 'Escape', code: 'Escape', keyCode: 27, which: 27,
                bubbles: true
              }));

              let tries = 0;
              function attemptSend() {
                const btn = findSend();
                if (btn) {
                  btn.click();
                  return;
                }
                tries++;
                if (tries < 8) {
                  setTimeout(attemptSend, 300);
                  return;
                }
                input.dispatchEvent(new KeyboardEvent('keydown', {
                  key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true
                }));
                input.dispatchEvent(new KeyboardEvent('keyup', {
                  key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true
                }));
              }
              setTimeout(attemptSend, location.hostname.indexOf('chatgpt.com') !== -1 ? 1500 : 400);
              return JSON.stringify({ok:true});
            })();
        """.trimIndent()

        runJs(script) { decoded ->
            try {
                val result = JSONObject(decoded)
                if (result.optBoolean("ok")) {
                    if (!isAgent) binding.promptInput.text?.clear()
                    status("${providerLabel()}에 전송 중")
                    uiHandler.postDelayed({ verifySubmitted(prompt, isAgent, attempt, seq) }, 3500)
                } else {
                    status("입력창을 찾지 못했습니다. 로그인 상태를 확인하세요.")
                    toast("${providerLabel()} 입력창을 찾지 못했습니다.")
                    if (isAgent) stopAgent("입력창 없음")
                }
            } catch (e: Exception) {
                Log.e(TAG, "send parse failed", e)
                status("전송 결과 확인 실패")
                if (isAgent) stopAgent("전송 실패")
            }
        }
    }

    private fun logPageState(reason: String) {
        val script = """
            (function() {
              const nodes = document.querySelectorAll(
                '.ds-markdown, [class*="markdown"], message-content, ' +
                'model-response, [data-message-author-role="assistant"], ' +
                '[data-qa="answer"], .prose'
              );
              const body = (document.body ? document.body.innerText : '') || '';
              return JSON.stringify({
                url: location.href,
                markdownCount: nodes.length,
                bodyLength: body.length,
                bodyTail: body.slice(-200).replace(/\s+/g, ' ')
              });
            })();
        """.trimIndent()

        runJs(script) { decoded ->
            try {
                val result = JSONObject(decoded)
                AppLog.log(
                    "화면 상태($reason) · ${result.optString("url")} · " +
                        "응답블록 ${result.optInt("markdownCount")}개 · " +
                        "본문 ${result.optInt("bodyLength")}자"
                )
                AppLog.log("화면 끝부분: ${result.optString("bodyTail")}")
            } catch (e: Exception) {
                Log.e(TAG, "log page state failed", e)
            }
        }
    }

    private fun verifySubmitted(
        prompt: String,
        isAgent: Boolean,
        attempt: Int,
        seq: Int = submitSeq
    ) {
        // 이미 다음 턴/다음 작업으로 넘어갔으면 옛 프롬프트를 다시
        // 보내거나 에이전트를 멈추지 않습니다. DONE 응답은 전송 확인
        // 재시도 체인보다 빨리 수집될 수 있습니다.
        if (seq != submitSeq) return
        val script = """
            (function() {
              const input = document.querySelector('#prompt-textarea')
                || document.querySelector('textarea[placeholder*="Ask"]')
                || document.querySelector('textarea[name="q"]')
                || document.querySelector('div.ProseMirror[contenteditable="true"]')
                || document.querySelector('rich-textarea .ql-editor[contenteditable="true"]')
                || document.querySelector('textarea')
                || document.querySelector('[contenteditable="true"]');
              const value = input
                ? (input.value !== undefined ? input.value : (input.innerText || ''))
                : '';
              const buttons = Array.from(
                document.querySelectorAll('button, [role="button"]')
              );
              const generating = buttons.some(function(el) {
                const label = (el.getAttribute('aria-label') || '') + ' ' +
                  (el.innerText || '') + ' ' + (el.className || '') + ' ' +
                  (el.getAttribute('data-testid') || '');
                return /stop|중지|停止|generating/i.test(label);
              }) || !!document.querySelector(
                '[data-testid="stop-button"], button[aria-label*="응답 중지"], ' +
                'button[aria-label*="Stop"]'
              );
              return JSON.stringify({
                inputEmpty: !value || value.trim().length === 0,
                generating: generating
              });
            })();
        """.trimIndent()

        runJs(script) { decoded ->
            if (seq != submitSeq) return@runJs
            try {
                val result = JSONObject(decoded)
                val inputEmpty = result.optBoolean("inputEmpty")
                val generating = result.optBoolean("generating")
                AppLog.log("전송 확인 · 입력창 비움=$inputEmpty · 생성중=$generating")
                if (!generating) logPageState("전송 확인")
                if (!inputEmpty && !generating) {
                    if (attempt < 4) {
                        AppLog.log("전송이 안 된 것으로 보여 다시 시도합니다 · ${attempt + 1}/4")
                        status("전송 재시도 중 · ${attempt + 1}/4")
                        uiHandler.postDelayed(
                            {
                                if (seq == submitSeq) {
                                    submitPrompt(prompt, isAgent, attempt + 1)
                                }
                            },
                            5000
                        )
                    } else {
                        status("전송 실패 · ${providerLabel()} 입력창을 확인하세요")
                        toast("전송이 안 됐습니다. ${providerLabel()} 화면을 확인하세요.")
                        if (isAgent) stopAgent("전송 실패")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "verify submit failed", e)
            }
        }
    }

    private fun forceDeepThink(showToast: Boolean) {
        val script = """
            (function() {
              const selectors = [
                'button[aria-label*="DeepThink" i]',
                'button[aria-label*="深度思考" i]',
                '[aria-pressed][class*="toggle"]'
              ];

              for (const selector of selectors) {
                const element = document.querySelector(selector);
                if (element) {
                  const before = element.getAttribute('aria-pressed');
                  if (before !== 'true') {
                    element.click();
                  }
                  return JSON.stringify({
                    found: true,
                    before: before,
                    label: element.getAttribute('aria-label') || ''
                  });
                }
              }
              return JSON.stringify({found:false});
            })();
        """.trimIndent()

        runJs(script) { decoded ->
            try {
                val result = JSONObject(decoded)
                if (result.optBoolean("found")) {
                    deepThinkOn = true
                    updateDeepThinkButton()
                    status("DeepThink(R1) 강제 활성화")
                    if (showToast) toast("DeepThink 활성화")
                } else {
                    status("DeepThink 버튼을 찾지 못했습니다.")
                    if (showToast) toast("DeepThink 버튼을 찾지 못했습니다.")
                }
            } catch (e: Exception) {
                Log.e(TAG, "deepthink parse failed", e)
            }
        }
    }

    private fun updateDeepThinkButton() {
        // 제공자 표시를 덮어쓰지 않습니다. 예전에는 DeepThink를 켜면
        // 버튼이 "DeepThink ON"으로 바뀌어 현재 제공자를 알 수 없었습니다.
        updateProviderButton()
    }

    private fun runJs(script: String, onResult: (String) -> Unit = {}) {
        binding.webView.evaluateJavascript(script) { raw ->
            onResult(decodeJsResult(raw))
        }
    }

    private fun decodeJsResult(raw: String?): String {
        if (raw.isNullOrBlank() || raw == "null") return ""
        return try {
            JSONTokener(raw).nextValue()?.toString().orEmpty()
        } catch (e: Exception) {
            raw
        }
    }

    // ---------- 공통 ----------

    /**
     * GitHub API·빌드 조회·다운로드 같은 네트워크 작업을 IO 디스패처에서 실행합니다.
     * lifecycleScope에 묶여 있어 화면이 파괴되면 진행 중인 호출과 UI 콜백이 함께 취소됩니다.
     */
    private fun bg(block: suspend () -> Unit) {
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "background failed", e)
                AppLog.log("백그라운드 작업 실패: ${e.javaClass.simpleName}: ${e.message}")
                status("작업 실패: ${e.message}")
            }
        }
    }

    /** IO 작업에서 메인 스레드로 안전하게 돌아섭니다. 파괴된 액티비티면 실행되지 않습니다. */
    private suspend fun ui(block: () -> Unit) {
        withContext(Dispatchers.Main.immediate) { block() }
    }

    private fun updateBackgroundWork() {
        uiHandler.post {
            if (agentRunning || pollingBuild) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                AgentService.start(
                    this,
                    if (agentRunning) "DeepSeek 에이전트 실행 중" else "빌드 확인 중"
                )
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                AgentService.stop(this)
            }
        }
    }

    private fun requestNotificationPermission() {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_NOTIFICATION_PERMISSION
            )
        }
    }

    private fun status(message: String) {
        AppLog.logStatus(message)
        uiHandler.post {
            binding.statusText.text = message
            updateStatusBadge(message)
        }
    }

    /** 상태 문구에 따라 헤더의 연결/단계 배지(● READY/RUNNING/DONE/ERROR)를 바꿉니다. */
    private fun updateStatusBadge(message: String) {
        val error = listOf(
            "실패", "오류", "중단", "거부", "초과", "취소", "없음",
            "중지", "못했", "불가", "한도"
        ).any { message.contains(it) }
        val done = !error && listOf("완료", "성공").any { message.contains(it) }
        val running = !error && !done && listOf(
            "대기", "시작", "전송", "실행", "요청", "확인",
            "받는 중", "가져오는 중", "준비 중", "중"
        ).any { message.contains(it) }
        val label: String
        val colorRes: Int
        when {
            error -> {
                label = "ERROR"
                colorRes = R.color.status_error
            }
            done -> {
                label = "DONE"
                colorRes = R.color.status_done
            }
            running -> {
                label = "RUNNING"
                colorRes = R.color.status_running
            }
            else -> {
                label = "READY"
                colorRes = R.color.status_ready
            }
        }
        val color = ContextCompat.getColor(this, colorRes)
        binding.statusBadge.text = "● $label"
        binding.statusBadge.setTextColor(color)
        binding.statusBadge.backgroundTintList = ColorStateList.valueOf(
            Color.argb(44, Color.red(color), Color.green(color), Color.blue(color))
        )
    }

    /** 빠른 지시 칩을 눌렀을 때 입력창에 바로 채웁니다. */
    private fun fillPrompt(text: String) {
        binding.promptInput.setText(text)
        binding.promptInput.setSelection(text.length)
    }

    /** SharedPreferences에 저장된 마지막 5개 지시를 골라 다시 사용합니다. */
    private fun showRecentInstructionsDialog() {
        val recent = settings.recentInstructions
        if (recent.isEmpty()) {
            toast("최근 지시가 없습니다.")
            return
        }
        val labels = recent.mapIndexed { index, item ->
            val first = item.lineSequence().firstOrNull()?.trim().orEmpty()
            val shown = if (first.length > 60) first.take(60) + "…" else first
            shown.ifBlank { "지시 ${index + 1}" }
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("최근 지시")
            .setItems(labels) { _, which -> fillPrompt(recent[which]) }
            .setNegativeButton("닫기", null)
            .show()
    }

    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            AppLog.log("앱 충돌: ${error.javaClass.simpleName}: ${error.message}")
            AppLog.log(error.stackTraceToString().take(3000))
            previous?.uncaughtException(thread, error)
        }
    }

    private fun showLogDialog() {
        val scroll = ScrollView(this)
        val textView = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        scroll.addView(textView)

        fun refresh() {
            textView.text = AppLog.text().ifBlank { "(로그 없음)" }
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
        refresh()

        val refresher = object : Runnable {
            override fun run() {
                refresh()
                uiHandler.postDelayed(this, 2000)
            }
        }
        uiHandler.postDelayed(refresher, 2000)

        val dialog = AlertDialog.Builder(this)
            .setTitle("로그 (2초마다 갱신)")
            .setView(scroll)
            .setPositiveButton("복사") { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("DSA 로그", AppLog.text()))
                toast("로그 복사됨")
            }
            .setNeutralButton("지우기", null)
            .setNegativeButton("닫기", null)
            .setOnDismissListener { uiHandler.removeCallbacks(refresher) }
            .show()

        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            AppLog.clear()
            refresh()
        }
    }

    private fun toast(message: String) {
        uiHandler.post {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun dialogLabel(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 13f
        }
    }

    private fun dialogEdit(hint: String, value: String, password: Boolean = false): EditText {
        return EditText(this).apply {
            this.hint = hint
            setText(value)
            setSingleLine(true)
            if (password) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
        }
    }

    private fun dialogForm(vararg views: View): LinearLayout {
        val pad = (20 * resources.displayMetrics.density).toInt()
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            views.forEach { addView(it) }
        }
    }

    override fun onPause() {
        // 에이전트 실행 중에는 다른 앱을 봐도 DeepSeek 페이지가 멈추지 않게 합니다.
        if (!agentRunning) {
            binding.webView.onPause()
        } else {
            binding.webView.resumeTimers()
        }
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        binding.webView.onResume()
    }

    override fun onDestroy() {
        agentRunning = false
        pollingBuild = false
        sourceFetchJob?.cancel()
        sourceFetchJob = null
        uiHandler.removeCallbacksAndMessages(null)
        binding.webView.destroy()
        super.onDestroy()
    }

    private val ACCOUNT_RETRY_SCRIPT = """
        (function() {
          const retry = Array.from(document.querySelectorAll('button'))
            .find(function (button) {
              return /다시 시도|retry/i.test(button.innerText || '');
            });
          if (retry) retry.click();
          return JSON.stringify({clicked: !!retry});
        })();
    """.trimIndent()

    private val RESPONSE_SCRIPT = """
        (function() {
          const all = Array.from(document.querySelectorAll(
            '.ds-markdown, [class*="markdown"], message-content, ' +
            '.model-response-text, [class*="response-content"], ' +
            'model-response, .response-container, [data-response-index], ' +
            '[data-message-author-role="assistant"], [data-qa="answer"], .prose, ' +
            'article[data-testid^="conversation-turn"]'
          ));
          // 코드블록 등 중첩된 markdown 조각을 제외하고 최상위 답변 블록만 남깁니다.
          const topNodes = all.filter(function(el) {
            return !all.some(function(other) {
              return other !== el && other.contains(el);
            });
          });
          // 사용자 프롬프트 블록(ChatGPT article 등)은 답변이 아닙니다.
          // 예전에는 프롬프트 블록이 마지막으로 잡혀 본문 폴백이 소스
          // 꼬리를 붙였고, 프롬프트로 보여 DONE/PATCH 응답까지
          // 수집이 막혔습니다.
          function isPromptLike(t) {
            return t.includes('출력 규칙') &&
              (t.includes('[현재 소스 파일들]') ||
               t.includes('--- 현재 파일:') ||
               t.includes('===FILE: 저장소'));
          }
          const nodes = topNodes.filter(function(el) {
            return !isPromptLike(el.innerText || '');
          });
          let text = nodes.length
            ? (nodes[nodes.length - 1].innerText || '')
            : '';
          // 답변 블록이 마지막이 아닐 수 있어, PATCH/FILE이 있는
          // 블록을 우선합니다.
          for (let i = nodes.length - 1; i >= 0; i--) {
            const t = nodes[i].innerText || '';
            if (t.includes('PATCH:') || t.includes('FILE:')) {
              text = t;
              break;
            }
          }
          const bodyText = (document.body ? document.body.innerText : '') || '';
          // ChatGPT 모바일 웹은 응답 블록이 0개인데 본문에 PATCH가
          // 그대로 있습니다. 마지막 PATCH/FILE 헤더부터를 답변으로 봅니다.
          // 단, 그 헤더가 프롬프트 안 템플릿이면 뒤에 소스가 붙으므로
          // 프롬프트 표시가 없는 조각만 받습니다.
          if (bodyText && !text.includes('PATCH:') && !text.includes('FILE:')) {
            const patchIdx = Math.max(
              bodyText.lastIndexOf('===PATCH:'),
              bodyText.lastIndexOf('===FILE:')
            );
            if (patchIdx >= 0) {
              let sliced = bodyText.slice(patchIdx);
              const footers3 = ['ChatGPT는 실수할 수 있습니다', '최신 응답',
                'Gemini는 AI이며', '대화 공유', 'Docs로 내보내기'];
              for (const footer of footers3) {
                const cut = sliced.indexOf(footer);
                if (cut >= 0) sliced = sliced.slice(0, cut);
              }
              sliced = sliced.trim();
              if (!isPromptLike(sliced) &&
                  !sliced.includes('--- 현재 파일:')) {
                text = sliced;
              }
            }
          }
          const promptEcho = isPromptLike(text);
          // DONE 하나뿐인 응답은 짧아도 완성된 답변입니다. 예전에는
          // 30자 미만이라 본문 폴백이 소스 꼬리와 화면 버튼 글자를
          // 붙여 수집이 막혔습니다.
          const isDoneOnly = text.trim().toUpperCase() === 'DONE';
          if ((text.trim().length < 30 || promptEcho) && !isDoneOnly && bodyText) {
            // ChatGPT 모바일 웹처럼 응답 블록 셀렉터가 안 맞는 경우,
            // 프롬프트 규칙 끝부분 뒤부터를 답변으로 봅니다.
            const marker = '바꾸지 마.';
            let idx = bodyText.lastIndexOf('Gemini의 응답');
            if (idx >= 0) {
              text = bodyText.slice(idx + 'Gemini의 응답'.length);
              const footers2 = ['Gemini는 AI이며'];
              for (const footer of footers2) {
                const cut = text.indexOf(footer);
                if (cut >= 0) text = text.slice(0, cut);
              }
              text = text.trim();
            } else {
            idx = bodyText.lastIndexOf(marker);
            if (idx >= 0) {
              const sliced = bodyText.slice(idx + marker.length);
              // 규칙 뒤에 소스 파일이 이어지면 프롬프트 중간을 자른
              // 것이므로 답변으로 쓰지 않습니다.
              if (!sliced.includes('--- 현재 파일:') &&
                  !sliced.includes('[현재 소스 파일들]')) {
                text = sliced;
                const footers = ['ChatGPT는 실수할 수 있습니다', '최신 응답', '앱에서 계속 코딩하기',
                  'Gemini는 AI이며', '대화 공유', 'Docs로 내보내기', 'Gmail 초안 작성',
                  'Plus로 업그레이드', '이 대화가 길어질수록', '광고 옵션'];
                for (const footer of footers) {
                  const cut = text.indexOf(footer);
                  if (cut >= 0) text = text.slice(0, cut);
                }
                text = text.trim().replace(/^Gemini의 응답\s*/, '');
              } else if (promptEcho) {
                text = '';
              }
            }
            }
          }
          // 짧은 응답 뒤에 화면 버튼 글자(복사 등)가 붙으면 DONE이
          // 마지막 줄이 아니게 됩니다. 짧은 텍스트에서 DONE 줄 뒤
          // 짧은 줄만 남았으면 DONE에서 자릅니다.
          if (text.length < 200) {
            const lines = text.split('\n');
            for (let i = lines.length - 1; i >= 0; i--) {
              if (lines[i].trim().toUpperCase() === 'DONE') {
                const tail = lines.slice(i + 1)
                  .filter(function(l) { return l.trim().length > 0; });
                if (tail.length > 0 && tail.length <= 3 &&
                    tail.every(function(l) { return l.trim().length < 20; })) {
                  text = lines.slice(0, i + 1).join('\n').trim();
                }
                break;
              }
            }
          }

          const buttons = Array.from(document.querySelectorAll('button, [role="button"]'));
          const generating = buttons.some(function(button) {
            const label = (button.getAttribute('aria-label') || '') + ' ' +
              (button.innerText || '') + ' ' + (button.className || '');
            return /stop|중지|停止|generating/i.test(label);
          }) || !!document.querySelector(
            '[data-testid="stop-button"], button[aria-label*="응답 중지"], ' +
            'button[aria-label*="Stop generating"]'
          );

          const body = (document.body ? document.body.innerText : '') || '';
          const limitHit = /사용 한도|한도에 도달|서버 과부하|rate limit|usage limit|overloaded|too many requests/i
            .test(body.slice(-3000));
          const accountChanged =
            /계정이 변경되었습니다|account has changed/i.test(body.slice(-3000));
          // 여기서는 읽기만 합니다. 다시 시도 클릭은 횟수·간격을 제한하는
          // ACCOUNT_RETRY_SCRIPT로 따로 합니다.
          return JSON.stringify({
            text: text,
            generating: generating,
            count: nodes.length,
            limitHit: limitHit,
            accountChanged: accountChanged
          });
        })();
    """.trimIndent()
}
