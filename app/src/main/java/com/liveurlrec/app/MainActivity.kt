package com.liveurlrec.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.liveurlrec.app.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Collections
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var streamAdapter: StreamAdapter

    private val detectedStreams = LinkedHashMap<String, StreamInfo>()
    private val probedUrls = Collections.synchronizedSet(HashSet<String>())
    private var selectedStream: StreamInfo? = null
    private var scanPollJob: Job? = null
    private var lastSavedUri: Uri? = null

    private val mobileUa =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"
    private val desktopUa =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupRecyclerView()
        setupWebView()
        setupListeners()
        observeRecordingStatus()
        requestNeededPermissions()
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            val urlRegex = Regex("""https?://\S+""")
            val extracted = urlRegex.find(sharedText)?.value ?: sharedText.trim()
            if (extracted.isNotEmpty()) {
                binding.etPageUrl.setText(extracted)
                scanPageUrl(extracted)
            }
        }
    }

    private fun setupRecyclerView() {
        streamAdapter = StreamAdapter { info ->
            selectedStream = info
            binding.etStreamUrl.setText(info.url)
        }
        binding.rvStreams.layoutManager = LinearLayoutManager(this)
        binding.rvStreams.adapter = streamAdapter
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(binding.webView, true)

        binding.webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
            userAgentString = mobileUa
        }

        binding.webView.addJavascriptInterface(JsStreamBridge(), "LiveUrlRecBridge")
        binding.webView.webChromeClient = WebChromeClient()

        binding.webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                view?.evaluateJavascript(StreamDetector.INJECTED_SNIFFER_JS, null)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                view?.evaluateJavascript(StreamDetector.INJECTED_SNIFFER_JS, null)
                view?.evaluateJavascript("window.__liveUrlRecScanDom && window.__liveUrlRecScanDom();", null)
                binding.tvScanStatus.text = if (detectedStreams.isEmpty()) {
                    "Page loaded. Waiting for player/stream requests (tap 'Show Page' to press Play if needed)."
                } else {
                    "Detected ${detectedStreams.size} stream candidate(s)."
                }
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val reqUrl = request?.url?.toString() ?: return null
                val headers = LinkedHashMap<String, String>()
                request.requestHeaders?.forEach { (k, v) -> headers[k] = v }
                if (!headers.keys.any { it.equals("User-Agent", true) }) {
                    headers["User-Agent"] = if (binding.switchDesktopUa.isChecked) desktopUa else mobileUa
                }
                val cookies = CookieManager.getInstance().getCookie(reqUrl)
                if (!cookies.isNullOrBlank() && !headers.keys.any { it.equals("Cookie", true) }) {
                    headers["Cookie"] = cookies
                }

                val directType = StreamDetector.classifyUrl(reqUrl)
                if (directType != null) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        val isDrm = if (directType == StreamType.HLS || directType == StreamType.DASH) {
                            StreamDetector.checkManifestForDrm(reqUrl, headers)
                        } else {
                            false
                        }
                        addDetectedStream(
                            StreamInfo(
                                url = reqUrl,
                                type = directType,
                                headers = headers,
                                source = "Network",
                                isDrm = isDrm
                            )
                        )
                    }
                } else if (StreamDetector.shouldProbeMime(reqUrl) && probedUrls.add(reqUrl)) {
                    lifecycleScope.launch(Dispatchers.IO) {
                        val (probedType, isDrm) = StreamDetector.probeRemoteStream(reqUrl, headers)
                        if (probedType != null) {
                            addDetectedStream(
                                StreamInfo(
                                    url = reqUrl,
                                    type = probedType,
                                    headers = headers,
                                    source = "MIME-Probe",
                                    isDrm = isDrm
                                )
                            )
                        }
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }
        }
    }

    private fun setupListeners() {
        binding.btnPaste.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty().trim()
            if (text.isNotEmpty()) {
                binding.etPageUrl.setText(text)
            } else {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnScan.setOnClickListener {
            val raw = binding.etPageUrl.text?.toString().orEmpty()
            scanPageUrl(raw)
        }

        binding.switchDesktopUa.setOnCheckedChangeListener { _, isChecked ->
            binding.webView.settings.userAgentString = if (isChecked) desktopUa else mobileUa
        }

        binding.btnToggleBrowser.setOnClickListener {
            val visible = binding.webContainer.visibility == View.VISIBLE
            binding.webContainer.visibility = if (visible) View.GONE else View.VISIBLE
            binding.btnToggleBrowser.text = if (visible) "Show Page" else "Hide Page"
        }

        binding.btnRecord.setOnClickListener {
            val phase = RecordingService.status.value.phase
            if (phase == RecPhase.RECORDING || phase == RecPhase.PROBING || phase == RecPhase.FINALIZING) {
                stopRecordingService()
            } else {
                startRecordingService()
            }
        }

        binding.btnOpenVideo.setOnClickListener {
            val uri = lastSavedUri ?: return@setOnClickListener
            val playIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try {
                startActivity(Intent.createChooser(playIntent, "Open MP4 with"))
            } catch (_: Throwable) {
                Toast.makeText(this, "No video player found", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun scanPageUrl(rawInput: String) {
        val normalized = StreamDetector.normalizeUrl(rawInput)
        if (normalized.isEmpty()) {
            Toast.makeText(this, "Please enter a URL", Toast.LENGTH_SHORT).show()
            return
        }

        detectedStreams.clear()
        probedUrls.clear()
        selectedStream = null
        binding.etStreamUrl.setText("")
        streamAdapter.submitList(emptyList(), null)

        if (StreamDetector.isDirectStreamUrl(normalized)) {
            val type = StreamDetector.classifyUrl(normalized) ?: StreamType.OTHER
            val info = StreamInfo(
                url = normalized,
                type = type,
                headers = mapOf("User-Agent" to if (binding.switchDesktopUa.isChecked) desktopUa else mobileUa),
                source = "Direct URL"
            )
            addDetectedStream(info)
            binding.tvScanStatus.text = "Direct stream URL detected (${type.label}). Ready to record."
            return
        }

        binding.tvScanStatus.text = "Scanning webpage & intercepting live streams..."
        binding.webView.stopLoading()
        binding.webView.loadUrl(normalized)

        scanPollJob?.cancel()
        scanPollJob = lifecycleScope.launch {
            repeat(15) {
                delay(2000L)
                binding.webView.evaluateJavascript(
                    "window.__liveUrlRecScanDom && window.__liveUrlRecScanDom();",
                    null
                )
            }
        }
    }

    private fun addDetectedStream(info: StreamInfo) {
        runOnUiThread {
            val existing = detectedStreams[info.url]
            if (existing != null && existing.headers.size >= info.headers.size) {
                return@runOnUiThread
            }
            detectedStreams[info.url] = info

            val hasPlaylist = detectedStreams.values.any {
                it.type == StreamType.HLS || it.type == StreamType.DASH ||
                    it.type == StreamType.RTMP || it.type == StreamType.RTSP
            }

            val sorted = detectedStreams.values
                .filterNot { hasPlaylist && it.type == StreamType.TS }
                .sortedByDescending { it.type.priority }

            val best = sorted.firstOrNull()
            if (selectedStream == null ||
                (best != null && best.type.priority > (selectedStream?.type?.priority ?: 0))
            ) {
                selectedStream = best
                if (best != null) {
                    binding.etStreamUrl.setText(best.url)
                }
            }

            streamAdapter.submitList(sorted, selectedStream?.url)
            binding.tvScanStatus.text = "Detected ${sorted.size} stream(s). Best: ${selectedStream?.type?.label ?: "None"}"
        }
    }

    private fun startRecordingService() {
        val streamUrl = binding.etStreamUrl.text?.toString()?.trim().orEmpty()
        if (streamUrl.isEmpty()) {
            Toast.makeText(this, "No stream URL extracted yet", Toast.LENGTH_SHORT).show()
            return
        }

        val headers = HashMap<String, String>()
        val matched = detectedStreams[streamUrl] ?: selectedStream
        if (matched != null && matched.url == streamUrl) {
            headers.putAll(matched.headers)
        } else {
            val ua = if (binding.switchDesktopUa.isChecked) desktopUa else mobileUa
            headers["User-Agent"] = ua
            val pageUrl = binding.etPageUrl.text?.toString()?.trim().orEmpty()
            if (pageUrl.startsWith("http")) {
                headers["Referer"] = pageUrl
            }
        }

        val intent = Intent(this, RecordingService::class.java).apply {
            action = RecordingService.ACTION_START
            putExtra(RecordingService.EXTRA_URL, streamUrl)
            putExtra(RecordingService.EXTRA_HEADERS, headers)
            putExtra(RecordingService.EXTRA_FORCE_REENCODE, binding.switchForceH264.isChecked)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopRecordingService() {
        val intent = Intent(this, RecordingService::class.java).apply {
            action = RecordingService.ACTION_STOP
        }
        startService(intent)
    }

    private fun observeRecordingStatus() {
        lifecycleScope.launch {
            RecordingService.status.collect { st ->
                binding.tvRecState.text = st.message
                binding.tvRecStats.text = "Duration: ${formatDuration(st.elapsedMs)}  |  Size: ${formatSize(st.fileSizeBytes)}"
                binding.tvRecDetails.text = st.details

                val active = st.phase == RecPhase.PROBING ||
                    st.phase == RecPhase.RECORDING ||
                    st.phase == RecPhase.FINALIZING

                if (active) {
                    binding.btnRecord.text = getString(R.string.btn_stop_rec)
                    binding.btnRecord.setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.accent_red))
                    binding.btnRecord.isEnabled = st.phase != RecPhase.FINALIZING
                } else {
                    binding.btnRecord.text = getString(R.string.btn_start_rec)
                    binding.btnRecord.setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.accent_green))
                    binding.btnRecord.isEnabled = true
                }

                if (st.phase == RecPhase.SAVED && st.savedUri != null) {
                    lastSavedUri = st.savedUri
                    binding.btnOpenVideo.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (perms.isNotEmpty()) {
            permissionLauncher.launch(perms.toTypedArray())
        }
    }

    private fun formatDuration(ms: Long): String {
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    }

    private fun formatSize(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.2f MB", mb)
    }

    inner class JsStreamBridge {
        @JavascriptInterface
        fun onJsStreamFound(url: String, source: String) {
            val type = StreamDetector.classifyUrl(url) ?: return
            val ua = if (binding.switchDesktopUa.isChecked) desktopUa else mobileUa
            val headers = LinkedHashMap<String, String>()
            headers["User-Agent"] = ua
            val pageUrl = binding.etPageUrl.text?.toString()?.trim().orEmpty()
            if (pageUrl.startsWith("http")) {
                headers["Referer"] = pageUrl
            }
            val cookies = CookieManager.getInstance().getCookie(url)
            if (!cookies.isNullOrBlank()) {
                headers["Cookie"] = cookies
            }

            addDetectedStream(
                StreamInfo(
                    url = url,
                    type = type,
                    headers = headers,
                    source = source
                )
            )
        }
    }

    override fun onDestroy() {
        scanPollJob?.cancel()
        binding.webView.destroy()
        super.onDestroy()
    }
}
