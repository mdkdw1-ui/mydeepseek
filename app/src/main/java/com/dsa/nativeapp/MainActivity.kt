package com.dsa.nativeapp

import android.annotation.SuppressLint
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.dsa.nativeapp.databinding.ActivityMainBinding
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var deepThinkOn = false

    private val uiHandler = Handler(Looper.getMainLooper())
    private var agentRunning = false
    private var agentTurn = 0
    private var lastCaptured = ""
    private var stableCount = 0
    private var currentTask = ""
    private val transcript = StringBuilder()

    companion object {
        private const val TAG = "DsaNative"
        private const val START_URL = "https://chat.deepseek.com/"
        private const val MAX_AGENT_TURNS = 3
        private const val MAX_WAIT_SECONDS = 180
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        WebView.setWebContentsDebuggingEnabled(true)

        setupWebView()
        setupControls()
        setupBackNavigation()

        binding.webView.loadUrl(START_URL)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val settings = binding.webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.loadWithOverviewMode = true
        settings.useWideViewPort = true
        settings.builtInZoomControls = false
        settings.displayZoomControls = false
        settings.mediaPlaybackRequiresUserGesture = false

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(binding.webView, true)
        }

        binding.webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url?.contains("chat.deepseek.com") == true) {
                    status("로그인 세션 유지 중 · DeepThink 강제 준비")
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

        binding.newChatButton.setOnClickListener {
            binding.webView.loadUrl(START_URL)
            status("새 대화 열기")
        }

        binding.deepThinkButton.setOnClickListener {
            forceDeepThink(showToast = true)
        }

        binding.sendButton.setOnClickListener {
            sendPrompt()
        }

        binding.agentButton.setOnClickListener {
            startAgent()
        }

        binding.stopButton.setOnClickListener {
            stopAgent("사용자 중지")
        }

        binding.termuxButton.setOnClickListener {
            runTermuxCommand("pwd && whoami && date")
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

    private fun startAgent() {
        if (agentRunning) {
            toast("이미 에이전트가 실행 중입니다.")
            return
        }

        val task = binding.promptInput.text?.toString()?.trim().orEmpty()
        if (task.isEmpty()) {
            toast("작업 지시를 입력하세요.")
            return
        }

        agentRunning = true
        agentTurn = 0
        currentTask = task
        transcript.setLength(0)
        lastCaptured = ""
        stableCount = 0

        binding.agentButton.isEnabled = false
        binding.stopButton.visibility = View.VISIBLE
        binding.promptInput.text?.clear()

        status("에이전트 시작 · DeepThink 확인 중")
        forceDeepThink(showToast = false)
        uiHandler.postDelayed({ sendAgentTurn() }, 400)
    }

    private fun sendAgentTurn() {
        if (!agentRunning) return

        val instruction = if (agentTurn == 0) {
            currentTask
        } else {
            "이전 답변을 이어서 진행해줘. 아직 끝나지 않았다면 다음 단계만 수행하고, 완료됐으면 마지막에 DONE이라고 써."
        }

        val prompt = """
            [미니 코딩 에이전트]
            작업:
            $instruction

            규칙:
            1. 한국어로 답변해.
            2. 파일이 필요하면 전체 경로와 전체 코드를 포함해.
            3. 실행할 수 없는 작업은 그 이유를 짧게 설명해.
            4. 작업이 끝났으면 응답 마지막에 DONE 이라고 써.
        """.trimIndent()

        lastCaptured = ""
        stableCount = 0
        status("에이전트 요청 전송 · ${agentTurn + 1}/$MAX_AGENT_TURNS")
        submitPrompt(prompt, isAgent = true)
        uiHandler.postDelayed({ pollResponse(0) }, 1800)
    }

    private fun pollResponse(attempt: Int) {
        if (!agentRunning) return
        if (attempt >= MAX_WAIT_SECONDS) {
            finishAgent("응답 시간 초과", saveTranscript().takeIf { transcript.isNotEmpty() })
            return
        }

        runJs(RESPONSE_SCRIPT) { decoded ->
            if (!agentRunning) return@runJs
            try {
                val result = JSONObject(decoded)
                val text = result.optString("text").trim()
                val generating = result.optBoolean("generating")

                if (text.isNotBlank() && text == lastCaptured && !generating) {
                    stableCount++
                } else {
                    stableCount = 0
                }
                lastCaptured = text

                if (text.isNotBlank() && stableCount >= 2) {
                    onAgentResponse(text)
                } else {
                    status("에이전트 응답 대기 · ${attempt + 1}s")
                    uiHandler.postDelayed({ pollResponse(attempt + 1) }, 1000)
                }
            } catch (e: Exception) {
                Log.e(TAG, "poll parse failed", e)
                status("응답 읽기 실패 · 재시도")
                uiHandler.postDelayed({ pollResponse(attempt + 1) }, 1000)
            }
        }
    }

    private fun onAgentResponse(text: String) {
        agentTurn++
        transcript.append("\n\n## Turn ").append(agentTurn).append("\n\n").append(text)
        val done = Regex("\\bDONE\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)

        if (!done && agentTurn < MAX_AGENT_TURNS) {
            status("다음 단계 요청 · ${agentTurn}/$MAX_AGENT_TURNS")
            sendAgentTurn()
        } else {
            val file = saveTranscript()
            finishAgent("에이전트 완료 · ${agentTurn}턴", file)
        }
    }

    private fun saveTranscript(): File {
        val dir = File(getExternalFilesDir(null), "agent_outputs").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val file = File(dir, "agent_$stamp.md")
        file.writeText(
            "# Task\n\n$currentTask\n\n# Transcript\n$transcript\n"
        )
        return file
    }

    private fun finishAgent(message: String, file: File?) {
        agentRunning = false
        binding.agentButton.isEnabled = true
        binding.stopButton.visibility = View.GONE

        if (file != null) {
            status("$message · ${file.name}")
            toast("저장 완료: ${file.absolutePath}")
        } else {
            status(message)
            toast(message)
        }
    }

    private fun stopAgent(reason: String) {
        if (!agentRunning) return
        agentRunning = false
        binding.agentButton.isEnabled = true
        binding.stopButton.visibility = View.GONE

        if (transcript.isNotEmpty()) {
            val file = saveTranscript()
            status("에이전트 중지 · 부분 저장 ${file.name}")
            toast("부분 저장: ${file.absolutePath}")
        } else {
            status("에이전트 중지 · $reason")
            toast("에이전트 중지")
        }
    }

    private fun runTermuxCommand(command: String) {
        if (!TermuxBridge.isInstalled(this)) {
            toast("Termux 앱이 설치되어 있지 않습니다.")
            status("Termux 브리지 사용 불가")
            return
        }

        if (TermuxBridge.run(this, command)) {
            status("Termux 명령 전송됨")
            uiHandler.postDelayed({ pollTermuxResult(0) }, 700)
        } else {
            status("Termux 명령 전송 실패")
            toast("Termux 브리지 실행에 실패했습니다.")
        }
    }

    private fun pollTermuxResult(attempt: Int) {
        if (attempt >= 30) {
            status("Termux 응답 시간 초과")
            return
        }

        val exitCode = TermuxBridge.readExitCode(this)
        if (exitCode == null) {
            status("Termux 실행 대기 · ${attempt + 1}s")
            uiHandler.postDelayed({ pollTermuxResult(attempt + 1) }, 1000)
            return
        }

        val output = TermuxBridge.readOutput(this).trim()
        status("Termux 종료 코드: $exitCode")

        if (output.isNotBlank()) {
            toast(output.take(400))
        } else {
            toast("Termux 완료 · exit $exitCode")
        }
    }

    private fun sendPrompt() {
        val prompt = binding.promptInput.text?.toString()?.trim().orEmpty()
        if (prompt.isEmpty()) {
            toast("작업 지시를 입력하세요.")
            return
        }

        forceDeepThink(showToast = false)
        binding.webView.postDelayed({ submitPrompt(prompt) }, 350)
    }

    private fun submitPrompt(prompt: String, isAgent: Boolean = false) {
        val quoted = JSONObject.quote(prompt)
        val script = """
            (function() {
              const text = $quoted;
              const input = document.querySelector('textarea')
                || document.querySelector('div[contenteditable="true"]')
                || document.querySelector('[contenteditable="true"]');

              if (!input) {
                return JSON.stringify({ok:false, reason:'input-not-found'});
              }

              input.focus();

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

              const buttons = Array.from(document.querySelectorAll('button'));
              const sendButton = buttons.find(function(button) {
                const label = (button.getAttribute('aria-label') || '') + ' ' + (button.innerText || '');
                return /send|发送/i.test(label) && !button.disabled;
              });

              if (sendButton) {
                setTimeout(function() { sendButton.click(); }, 120);
                return JSON.stringify({ok:true, mode:'button'});
              }

              input.dispatchEvent(new KeyboardEvent('keydown', {
                key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true
              }));
              input.dispatchEvent(new KeyboardEvent('keyup', {
                key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true
              }));
              return JSON.stringify({ok:true, mode:'enter'});
            })();
        """.trimIndent()

        runJs(script) { decoded ->
            try {
                val result = JSONObject(decoded)
                if (result.optBoolean("ok")) {
                    if (!isAgent) binding.promptInput.text?.clear()
                    status("전송 완료 · " + result.optString("mode"))
                } else {
                    status("입력창을 찾지 못했습니다. 로그인 상태를 확인하세요.")
                    toast("DeepSeek 입력창을 찾지 못했습니다.")
                    if (isAgent) stopAgent("입력창 없음")
                }
            } catch (e: Exception) {
                Log.e(TAG, "send parse failed", e)
                status("전송 결과 확인 실패")
                if (isAgent) stopAgent("전송 실패")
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
        binding.deepThinkButton.text = if (deepThinkOn) "DeepThink ON" else "DeepThink 강제"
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

    private fun status(message: String) {
        binding.statusText.text = message
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onPause() {
        binding.webView.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        binding.webView.onResume()
    }

    override fun onDestroy() {
        agentRunning = false
        uiHandler.removeCallbacksAndMessages(null)
        binding.webView.destroy()
        super.onDestroy()
    }

    private val RESPONSE_SCRIPT = """
        (function() {
          const nodes = Array.from(document.querySelectorAll(
            '.ds-markdown, [class*="markdown"]'
          ));
          const text = nodes.length
            ? (nodes[nodes.length - 1].innerText || '')
            : '';

          const buttons = Array.from(document.querySelectorAll('button'));
          const generating = buttons.some(function(button) {
            const label = (button.getAttribute('aria-label') || '') + ' ' + (button.innerText || '');
            return /stop|중지|停止|generating/i.test(label);
          });

          return JSON.stringify({text: text, generating: generating});
        })();
    """.trimIndent()
}
