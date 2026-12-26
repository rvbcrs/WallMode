package io.github.rvbcrs.wallmode

import java.io.FilterInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * Same-length rewrites in the first bytes of an RTSP connection (the DESCRIBE answer), so
 * Content-Length stays right. Data past [SCAN_LIMIT], the RTP stream, is never touched.
 * - media3 (up to 1.12 at least) rejects the SDP line `s= ` (RFC 4566's recommended form for an
 *   unnamed session, which mediamtx sends) because it trims each line before matching it: the
 *   space becomes `-`.
 * - media3's Opus reader requires an Opus ID header in the RTP stream, which RFC 7587 senders such as
 *   UniFi Protect never send, so the whole stream fails ("ID Header missing"). The rtpmap encoding
 *   ` opus` becomes ` opux`, which media3 does not know and skips; the camera's AAC track still plays.
 */
internal class RtspSdpFix(input: InputStream) : FilterInputStream(input) {
    private var scanned = 0
    private var lastFour = 0

    override fun read(): Int {
        val byte = super.read()
        return if (byte < 0) byte else fix(byte)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = super.read(b, off, len)
        for (i in off until off + n) b[i] = fix(b[i].toInt() and 0xFF).toByte()
        return n
    }

    // ponytail: also renames "s= Name" to "s=-Name" and any " opus" to " opux"; both are cosmetic elsewhere in an SDP.
    private fun fix(byte: Int): Int {
        if (scanned >= SCAN_LIMIT) return byte
        scanned++
        val out = when {
            byte == ' '.code && lastFour and 0xFFFFFF == SESSION_PREFIX -> '-'.code
            (byte or 0x20) == 's'.code && lastFour or 0x00202020 == OPUS_PREFIX -> byte - 's'.code + 'x'.code
            else -> byte
        }
        lastFour = (lastFour shl 8) or out
        return out
    }

    internal companion object {
        const val SCAN_LIMIT = 64 * 1024
        private const val SESSION_PREFIX = ('\n'.code shl 16) or ('s'.code shl 8) or '='.code
        /** " opu" with its letters lowercased (OR 0x20), so OPUS and Opus match too. */
        private const val OPUS_PREFIX = (' '.code shl 24) or ('o'.code shl 16) or ('p'.code shl 8) or 'u'.code
    }
}

/** Plain sockets whose input passes through [RtspSdpFix]; for media3's RTSP client. */
internal object RtspSdpFixSocketFactory : SocketFactory() {
    private class FixingSocket : Socket() {
        private val fixed by lazy { RtspSdpFix(super.getInputStream()) }
        override fun getInputStream(): InputStream = fixed
    }

    override fun createSocket(): Socket = FixingSocket()

    override fun createSocket(host: String, port: Int): Socket =
        FixingSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        FixingSocket().apply {
            bind(InetSocketAddress(localHost, localPort))
            connect(InetSocketAddress(host, port))
        }

    override fun createSocket(host: InetAddress, port: Int): Socket =
        FixingSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        FixingSocket().apply {
            bind(InetSocketAddress(localAddress, localPort))
            connect(InetSocketAddress(address, port))
        }
}
