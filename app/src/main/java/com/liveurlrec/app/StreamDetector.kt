package com.liveurlrec.app

import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

object StreamDetector {

    private val IGNORED_EXTENSIONS = setOf(
        ".js", ".css", ".png", ".jpg", ".jpeg", ".gif", ".svg", ".webp",
        ".woff", ".woff2", ".ttf", ".otf", ".ico", ".json", ".xml", ".vtt", ".srt"
    )

    private val SEGMENT_PATTERNS = listOf(
        ".m4s", "seg-", "segment-", "chunk-", "frag-"
    )

    fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return if (trimmed.contains("://")) trimmed else "https://$trimmed"
    }

    fun isDirectStreamUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        if (lower.startsWith("rtmp://") || lower.startsWith("rtmps://") ||
            lower.startsWith("rtsp://") || lower.startsWith("srt://") ||
            lower.startsWith("mms://")
        ) {
            return true
        }
        return classifyUrl(url) != null
    }

    fun classifyUrl(url: String): StreamType? {
        val clean = url.substringBefore('#').substringBefore('?').lowercase(Locale.US)
        val fullLower = url.lowercase(Locale.US)

        return when {
            fullLower.startsWith("rtmp://") || fullLower.startsWith("rtmps://") -> StreamType.RTMP
            fullLower.startsWith("rtsp://") -> StreamType.RTSP
            fullLower.startsWith("srt://") -> StreamType.OTHER
            clean.endsWith(".m3u8") || clean.endsWith(".m3u") ||
                fullLower.contains(".m3u8?") || fullLower.contains("playlist.m3u8") ||
                fullLower.contains("master.m3u8") || fullLower.contains("chunklist") -> StreamType.HLS
            clean.endsWith(".mpd") || fullLower.contains(".mpd?") -> StreamType.DASH
            clean.contains(".ism/manifest") -> StreamType.SMOOTH
            clean.endsWith(".flv") || fullLower.contains(".flv?") -> StreamType.FLV
            clean.endsWith(".mp4") || fullLower.contains(".mp4?") -> StreamType.MP4
            clean.endsWith(".webm") || fullLower.contains(".webm?") -> StreamType.WEBM
            clean.endsWith(".ts") && !clean.endsWith(".d.ts") -> StreamType.TS
            else -> null
        }
    }

    fun classifyMime(mime: String?): StreamType? {
        val m = mime?.lowercase(Locale.US)?.substringBefore(';')?.trim() ?: return null
        return when {
            m == "application/vnd.apple.mpegurl" || m == "application/x-mpegurl" ||
                m == "audio/mpegurl" || m == "audio/x-mpegurl" -> StreamType.HLS
            m == "application/dash+xml" -> StreamType.DASH
            m == "application/vnd.ms-sstr+xml" -> StreamType.SMOOTH
            m == "video/x-flv" || m == "flv-application/octet-stream" -> StreamType.FLV
            m == "video/mp4" -> StreamType.MP4
            m == "video/webm" -> StreamType.WEBM
            m == "video/mp2t" -> StreamType.TS
            m.startsWith("video/") -> StreamType.OTHER
            else -> null
        }
    }

    fun shouldProbeMime(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        val path = lower.substringBefore('?').substringBefore('#')
        if (IGNORED_EXTENSIONS.any { path.endsWith(it) }) return false
        if (SEGMENT_PATTERNS.any { path.contains(it) }) return false
        return lower.contains("stream") || lower.contains("live") ||
            lower.contains("manifest") || lower.contains("playlist") ||
            lower.contains("video") || lower.contains("hls") ||
            lower.contains("dash") || lower.contains("play") ||
            lower.contains("media") || lower.contains("m3u")
    }

    fun probeRemoteStream(url: String, headers: Map<String, String>): Pair<StreamType?, Boolean> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = 2500
                readTimeout = 2500
                instanceFollowRedirects = true
                headers.forEach { (k, v) ->
                    if (!k.equals("Accept-Encoding", ignoreCase = true)) {
                        setRequestProperty(k, v)
                    }
                }
            }
            val code = conn.responseCode
            val contentType = conn.contentType
            val detected = classifyMime(contentType)
            var isDrm = false

            if (code in 200..299 && (detected == StreamType.HLS || detected == StreamType.DASH)) {
                isDrm = checkManifestForDrm(url, headers)
            }
            Pair(detected, isDrm)
        } catch (_: Throwable) {
            Pair(null, false)
        } finally {
            conn?.disconnect()
        }
    }

    fun checkManifestForDrm(url: String, headers: Map<String, String>): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2500
                readTimeout = 2500
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            val text = conn.inputStream.bufferedReader().use { reader ->
                val buf = CharArray(8192)
                val read = reader.read(buf)
                if (read > 0) String(buf, 0, read) else ""
            }.lowercase(Locale.US)

            text.contains("skd://") ||
                text.contains("com.apple.streamingkeydelivery") ||
                text.contains("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed") ||
                text.contains("9a04f079-9840-4286-ab92-e65be0885f95")
        } catch (_: Throwable) {
            false
        } finally {
            conn?.disconnect()
        }
    }

    val INJECTED_SNIFFER_JS = """
        (function() {
            if (window.__liveUrlRecInstalled) return;
            window.__liveUrlRecInstalled = true;

            function report(url, src) {
                if (!url || typeof url !== 'string') return;
                if (url.startsWith('blob:') || url.startsWith('data:')) return;
                try {
                    if (window.LiveUrlRecBridge && window.LiveUrlRecBridge.onJsStreamFound) {
                        window.LiveUrlRecBridge.onJsStreamFound(url, src || 'JS');
                    }
                } catch (e) {}
            }

            function scanUrlText(text, src) {
                if (!text || typeof text !== 'string') return;
                var regex = /(https?:\/\/[^\s"'<>\\]+\.(?:m3u8|mpd|flv|mp4|webm|ts)(?:\?[^\s"'<>\\]*)?|rtmps?:\/\/[^\s"'<>\\]+|rtsp:\/\/[^\s"'<>\\]+)/gi;
                var matches = text.match(regex);
                if (matches) {
                    for (var i = 0; i < matches.length; i++) {
                        report(matches[i], src);
                    }
                }
            }

            try {
                var origPlay = HTMLMediaElement.prototype.play;
                HTMLMediaElement.prototype.play = function() {
                    if (this.currentSrc) report(this.currentSrc, 'VideoPlay');
                    if (this.src) report(this.src, 'VideoPlay');
                    return origPlay.apply(this, arguments);
                };

                var srcDesc = Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype, 'src');
                if (srcDesc && srcDesc.set) {
                    Object.defineProperty(HTMLMediaElement.prototype, 'src', {
                        get: srcDesc.get,
                        set: function(val) {
                            report(val, 'VideoSrc');
                            return srcDesc.set.call(this, val);
                        }
                    });
                }
            } catch (e) {}

            try {
                var origFetch = window.fetch;
                window.fetch = function(input) {
                    try {
                        var u = (typeof input === 'string') ? input : (input && input.url);
                        scanUrlText(u, 'Fetch');
                    } catch (e) {}
                    return origFetch.apply(this, arguments);
                };
            } catch (e) {}

            try {
                var origOpen = XMLHttpRequest.prototype.open;
                XMLHttpRequest.prototype.open = function(method, url) {
                    scanUrlText(url, 'XHR');
                    return origOpen.apply(this, arguments);
                };
            } catch (e) {}

            window.__liveUrlRecScanDom = function() {
                try {
                    document.querySelectorAll('video, source, audio').forEach(function(el) {
                        if (el.currentSrc) report(el.currentSrc, 'DOM');
                        if (el.src) report(el.src, 'DOM');
                        var ds = el.getAttribute('data-src') || el.getAttribute('data-stream');
                        if (ds) report(ds, 'DOM-Attr');
                    });

                    document.querySelectorAll('video').forEach(function(v) {
                        if (v.paused) {
                            try { v.muted = true; v.play().catch(function(){}); } catch (e) {}
                        }
                    });

                    if (document.documentElement) {
                        scanUrlText(document.documentElement.innerHTML, 'HTML');
                    }
                } catch (e) {}
            };

            setTimeout(window.__liveUrlRecScanDom, 800);
        })();
    """.trimIndent()
}
