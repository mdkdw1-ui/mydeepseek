package com.dsa.nativeapp

import android.annotation.SuppressLint
import android.os.Bundle
import android.util.Log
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

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var deepThinkOn = false

    companion object {
        private const val TAG = "DsaNative"
        private const val START_URL = "https://chat.deepseek.com/"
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

    private fun sendPrompt() {
        val prompt = binding.promptInput.text?.toString()?.trim().orEmpty()
        if (prompt.isEmpty()) {
            toast("작업 지시를 입력하세요.")
            return
        }

        forceDeepThink(showToast = false)
        binding.webView.postDelayed({ submitPrompt(prompt) }, 350)
    }

    private fun submitPrompt(prompt: String) {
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
                    binding.promptInput.text?.clear()
                    status("전송 완료 · " + result.optString("mode"))
                } else {
                    status("입력창을 찾지 못했습니다. 로그인 상태를 확인하세요.")
                    toast("DeepSeek 입력창을 찾지 못했습니다.")
                }
            } catch (e: Exception) {
                Log.e(TAG, "send parse failed", e)
                status("전송 결과 확인 실패")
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
        binding.webView.destroy()
        super.onDestroy()
    }
}
