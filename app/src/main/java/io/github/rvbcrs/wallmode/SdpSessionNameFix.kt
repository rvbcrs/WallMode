package io.github.rvbcrs.wallmode

import java.io.FilterInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * media3 (up to 1.12 at least) rejects the SDP line `s= ` (RFC 4566's recommended form for an
 * unnamed session, which mediamtx sends) because it trims each line before matching it. This
 * rewrites the space to `-` in the first bytes of an RTSP connection: same length, so
 * Content-Length stays right. Data past [SCAN_LIMIT], the RTP stream, is never touched.
 */
internal class SdpSessionNameFix(input: InputStream) : FilterInputStream(input) {
    private var scanned = 0
    private var lastThree = 0

    override fun read(): Int {
        val byte = super.read()
        return if (byte < 0) byte else fix(byte)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = super.read(b, off, len)
        for (i in off until off + n) b[i] = fix(b[i].toInt() and 0xFF).toByte()
        return n
    }

    // ponytail: also renames "s= Name" to "s=-Name"; the session name is cosmetic for playback.
    private fun fix(byte: Int): Int {
        if (scanned >= SCAN_LIMIT) return byte
        scanned++
        val out = if (byte == ' '.code && lastThree == SESSION_PREFIX) '-'.code else byte
        lastThree = ((lastThree shl 8) or out) and 0xFFFFFF
        return out
    }

    internal companion object {
        const val SCAN_LIMIT = 64 * 1024
        private const val SESSION_PREFIX = ('\n'.code shl 16) or ('s'.code shl 8) or '='.code
    }
}

/** Plain sockets whose input passes through [SdpSessionNameFix]; for media3's RTSP client. */
internal object SdpSessionNameFixSocketFactory : SocketFactory() {
    private class FixingSocket : Socket() {
        private val fixed by lazy { SdpSessionNameFix(super.getInputStream()) }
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
