package com.liveurlrec.app

enum class StreamType(val label: String, val priority: Int) {
    HLS("HLS", 100),
    DASH("DASH", 95),
    RTMP("RTMP", 90),
    RTSP("RTSP", 90),
    SMOOTH("SMOOTH", 85),
    FLV("FLV", 80),
    MP4("MP4", 75),
    WEBM("WEBM", 70),
    TS("MPEG-TS", 35),
    OTHER("STREAM", 50)
}

data class StreamInfo(
    val url: String,
    val type: StreamType,
    val headers: Map<String, String> = emptyMap(),
    val source: String = "Network",
    val isDrm: Boolean = false,
    val detectedAtMs: Long = System.currentTimeMillis()
)
