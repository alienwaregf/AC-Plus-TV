package com.acplus.tv.voice

import android.util.Base64
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.SecureRandom
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Tiny zero-dependency RFC 6455 WebSocket client over TLS/TCP (~140 lines).
 * Keeps AC+ APK size virtually unchanged while enabling full-duplex Gemini Live streaming.
 */
internal class MiniWebSocket(
    private val url: String,
    private val extraHeaders: Map<String, String> = emptyMap(),
    private val onOpen: () -> Unit,
    private val onText: (String) -> Unit,
    private val onBinary: (ByteArray) -> Unit = {},
    private val onClosed: (String) -> Unit,
) {
    @Volatile private var closed = false
    private var socket: Socket? = null
    private var out: OutputStream? = null
    private val writeLock = Any()
    private val rng = SecureRandom()

    fun connectAsync() {
        Thread({
            try {
                val uri = URI(url)
                val isTls = uri.scheme.equals("wss", ignoreCase = true)
                val host = uri.host ?: throw IOException("missing host")
                val port = if (uri.port > 0) uri.port else if (isTls) 443 else 80
                val path = buildString {
                    append(if (uri.rawPath.isNullOrEmpty()) "/" else uri.rawPath)
                    if (!uri.rawQuery.isNullOrEmpty()) append('?').append(uri.rawQuery)
                }

                val rawSocket = if (isTls) {
                    val s = SSLSocketFactory.getDefault().createSocket() as SSLSocket
                    s.connect(InetSocketAddress(host, port), 10_000)
                    s.startHandshake()
                    s
                } else {
                    Socket().apply { connect(InetSocketAddress(host, port), 10_000) }
                }
                rawSocket.soTimeout = 0
                socket = rawSocket
                val input = BufferedInputStream(rawSocket.getInputStream(), 16 * 1024)
                val output = rawSocket.getOutputStream()
                out = output

                // RFC 6455 HTTP Upgrade handshake
                val keyBytes = ByteArray(16).also { rng.nextBytes(it) }
                val wsKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP)
                val req = buildString {
                    append("GET $path HTTP/1.1\r\n")
                    append("Host: $host\r\n")
                    append("Upgrade: websocket\r\n")
                    append("Connection: Upgrade\r\n")
                    append("Sec-WebSocket-Key: $wsKey\r\n")
                    append("Sec-WebSocket-Version: 13\r\n")
                    for ((k, v) in extraHeaders) {
                        append("$k: $v\r\n")
                    }
                    append("\r\n")
                }
                output.write(req.toByteArray(Charsets.US_ASCII))
                output.flush()

                val statusLine = readHttpLine(input)
                if (!statusLine.contains(" 101 ")) {
                    throw IOException("WebSocket handshake failed: $statusLine")
                }
                while (true) {
                    val hdr = readHttpLine(input)
                    if (hdr.isEmpty()) break
                }

                onOpen()
                readLoop(input)
                if (!closed) {
                    closed = true
                    onClosed("EOF")
                }
            } catch (e: Exception) {
                if (!closed) {
                    closed = true
                    onClosed(e.message ?: e.javaClass.simpleName)
                }
            } finally {
                runCatching { socket?.close() }
            }
        }, "acplus-ws").start()
    }

    fun sendText(text: String) {
        sendFrame(0x1, text.toByteArray(Charsets.UTF_8))
    }

    fun close() {
        if (closed) return
        closed = true
        runCatching { sendFrame(0x8, ByteArray(0)) }
        runCatching { socket?.close() }
    }

    private fun sendFrame(opcode: Int, payload: ByteArray) {
        val os = out ?: return
        if (closed && opcode != 0x8) return
        synchronized(writeLock) {
            try {
                val mask = ByteArray(4).also { rng.nextBytes(it) }
                val header = ByteArrayOutputStream(14)
                header.write(0x80 or (opcode and 0x0F))
                val len = payload.size
                when {
                    len <= 125 -> header.write(0x80 or len)
                    len <= 65535 -> {
                        header.write(0x80 or 126)
                        header.write((len shr 8) and 0xFF)
                        header.write(len and 0xFF)
                    }
                    else -> {
                        header.write(0x80 or 127)
                        val l = len.toLong()
                        for (shift in 56 downTo 0 step 8) {
                            header.write(((l ushr shift) and 0xFF).toInt())
                        }
                    }
                }
                header.write(mask)
                val masked = ByteArray(len)
                for (i in 0 until len) {
                    masked[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
                }
                os.write(header.toByteArray())
                os.write(masked)
                os.flush()
            } catch (_: Exception) {
            }
        }
    }

    private fun readLoop(input: InputStream) {
        val fragBuf = ByteArrayOutputStream()
        var fragOpcode = 0
        while (!closed) {
            val b0 = input.read()
            if (b0 < 0) break
            val b1 = input.read()
            if (b1 < 0) break
            val fin = (b0 and 0x80) != 0
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var len = (b1 and 0x7F).toLong()
            if (len == 126L) {
                len = ((readByte(input) shl 8) or readByte(input)).toLong()
            } else if (len == 127L) {
                len = 0L
                for (i in 0 until 8) len = (len shl 8) or readByte(input).toLong()
            }
            val mask = if (masked) ByteArray(4).also { readFully(input, it) } else null
            val data = ByteArray(len.toInt())
            readFully(input, data)
            if (mask != null) {
                for (i in data.indices) data[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
            }

            when (opcode) {
                0x8 -> {
                    closed = true
                    val reason = if (data.size >= 2) {
                        val code = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
                        val text = if (data.size > 2) String(data, 2, data.size - 2, Charsets.UTF_8).trim() else ""
                        if (text.isNotEmpty()) "$code $text" else "closed ($code)"
                    } else {
                        "closed by server"
                    }
                    onClosed(reason)
                    return
                }
                0x9 -> sendFrame(0xA, data) // Ping -> Pong
                0xA -> Unit // Pong
                0x1, 0x2 -> {
                    if (fin) {
                        if (opcode == 0x1) onText(String(data, Charsets.UTF_8)) else onBinary(data)
                    } else {
                        fragBuf.reset()
                        fragBuf.write(data)
                        fragOpcode = opcode
                    }
                }
                0x0 -> {
                    fragBuf.write(data)
                    if (fin) {
                        val all = fragBuf.toByteArray()
                        fragBuf.reset()
                        if (fragOpcode == 0x1) onText(String(all, Charsets.UTF_8)) else onBinary(all)
                    }
                }
            }
        }
    }

    private fun readByte(input: InputStream): Int {
        val v = input.read()
        if (v < 0) throw EOFException()
        return v
    }

    private fun readFully(input: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) throw EOFException()
            off += n
        }
    }

    private fun readHttpLine(input: InputStream): String {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) throw EOFException()
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
        }
        return out.toString("UTF-8")
    }
}
