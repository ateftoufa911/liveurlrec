# LiveUrlRec

Android app that opens or scans any web page URL, detects live video streams playing on it (HLS `.m3u8`, DASH `.mpd`, RTMP, RTSP, FLV, TS, MP4, WebM), extracts the real stream URL along with HTTP headers (`Referer`, `Cookie`, `User-Agent`, `Origin`), and records the stream into **MP4 (H.264 + AAC)** controlled by a Start/Stop button.

## Features
- Paste or Share (`ACTION_SEND`) any web page URL directly into the app
- Multi-layer stream sniffer:
  - WebView network request interceptor (`shouldInterceptRequest`)
  - Extensionless media MIME type prober (`HEAD` inspection)
  - Injected JavaScript hooks (`video.play`, `src`, `fetch`, `XHR`, `MediaSource`, DOM/script scan)
- Foreground recording service with live timer, data counter, and notification controls
- `FFprobeKit` + `FFmpegKit` (`libx264` / H.264 copy + AAC + fragmented MP4)
- Saves recordings to `Movies/LiveUrlRec/`
- Automated APK builds via GitHub Actions -> GitHub Releases
