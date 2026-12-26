package io.github.rvbcrs.wallmode

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream

class RtspSdpFixTest {
    private val describe = "RTSP/1.0 200 OK\r\nCSeq: 2\r\nContent-Length: 40\r\n\r\n" +
        "v=0\r\no=- 0 0 IN IP4 127.0.0.1\r\ns= \r\nt=0 0\r\n"

    @Test
    fun namesAnUnnamedSessionWithoutChangingTheLength() {
        val fixed = RtspSdpFix(ByteArrayInputStream(describe.toByteArray())).readBytes().decodeToString()
        assertEquals(describe.replace("\r\ns= \r\n", "\r\ns=-\r\n"), fixed)
    }

    @Test
    fun fixesTheLineWhenItIsSplitAcrossReads() {
        val input = RtspSdpFix(ByteArrayInputStream(describe.toByteArray()))
        val out = StringBuilder()
        val buffer = ByteArray(3)
        while (true) {
            val n = input.read(buffer, 0, buffer.size)
            if (n < 0) break
            out.append(String(buffer, 0, n, Charsets.US_ASCII))
        }
        assertEquals(describe.replace("s= \r\n", "s=-\r\n"), out.toString())
    }

    @Test
    fun hidesOpusTracksMedia3CannotReadWithoutChangingTheLength() {
        val sdp = "m=audio 0 RTP/AVP 97\r\na=rtpmap:97 MPEG4-GENERIC/16000/1\r\n" +
            "m=audio 0 RTP/AVP 98\r\na=rtpmap:98 opus/48000/2\r\nm=audio 0 RTP/AVP 99\r\na=rtpmap:99 OPUS/48000/2\r\n"
        val fixed = RtspSdpFix(ByteArrayInputStream(sdp.toByteArray())).readBytes().decodeToString()
        assertEquals(sdp.replace(" opus/", " opux/").replace(" OPUS/", " OPUX/"), fixed)
    }

    @Test
    fun leavesDataAfterTheScanWindowUntouched() {
        val data = ByteArray(RtspSdpFix.SCAN_LIMIT) { 'x'.code.toByte() } + "\ns= ".toByteArray()
        assertEquals(data.decodeToString(), RtspSdpFix(ByteArrayInputStream(data)).readBytes().decodeToString())
    }
}
