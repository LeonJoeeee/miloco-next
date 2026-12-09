package com.miloco.core.miot

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.math.BigInteger
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.serialization.Serializable

@Serializable
data class MiotDeviceNetworkInfo(
    val did: String,
    val localIp: String,
    val mac: String = "",
    val model: String = "",
)

data class MissVendorCredentials(
    val vendorId: Int,
    val devicePublicKeyHex: String,
    val signHex: String,
    val p2pId: String = "",
)

data class MissMediaPacket(
    val codecId: Int,
    val sequence: Long,
    val flags: Int,
    val timestampMs: Long,
    val payload: ByteArray,
) {
    val isVideo: Boolean get() = codecId == CODEC_H264 || codecId == CODEC_H265
    val isAudio: Boolean get() = codecId == CODEC_PCM || codecId == CODEC_PCMU || codecId == CODEC_PCMA || codecId == CODEC_OPUS

    fun audioSampleRate(): Int = if (((flags ushr 3) and 0x0F) != 0) 16_000 else 8_000

    companion object {
        const val CODEC_H264 = 4
        const val CODEC_H265 = 5
        const val CODEC_PCM = 1024
        const val CODEC_PCMU = 1026
        const val CODEC_PCMA = 1027
        const val CODEC_OPUS = 1032
    }
}

data class AnnexBKeyframeBundle(
    val codecId: Int,
    val annexBBytes: ByteArray,
    val capturedAtMs: Long,
)

/**
 * Clean-room pure-Kotlin/JVM cryptographic primitives for Xiaomi MISS camera sessions
 * (RFC 7748 X25519 + NaCl `box.Precompute` HSalsa20 + RFC 8439 ChaCha20).
 * Runs identically across Linux, macOS, Windows, and Android API 26+ with zero native libraries.
 */
object MissCrypto {
    private val rng = SecureRandom()
    private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val A24: BigInteger = BigInteger.valueOf(121665)
    private val BASE_POINT_U: ByteArray = ByteArray(32).apply { this[0] = 9 }
    private val SIGMA: IntArray = intArrayOf(0x61707865, 0x3320646e, 0x79622d32, 0x6b206574)

    data class KeyPair(val publicKey: ByteArray, val privateKey: ByteArray) {
        val publicKeyHex: String get() = toHex(publicKey)
        val privateKeyHex: String get() = toHex(privateKey)
    }

    fun generateX25519KeyPair(): KeyPair {
        val priv = ByteArray(32).also { rng.nextBytes(it) }
        clampX25519Scalar(priv)
        val pub = x25519ScalarMult(priv, BASE_POINT_U)
        return KeyPair(publicKey = pub, privateKey = priv)
    }

    fun computeSharedKey(devicePublicHex: String, clientPrivate: ByteArray): ByteArray {
        val devPub = fromHex(devicePublicHex.trim())
        require(devPub.size == 32) { "Expected 32-byte device X25519 public key, got ${devPub.size}" }
        require(clientPrivate.size == 32) { "Expected 32-byte client X25519 private key" }
        val rawEcdh = x25519ScalarMult(clientPrivate, devPub)
        return hsalsa20(rawEcdh, ByteArray(16))
    }

    fun encodePacket(plaintext: ByteArray, key32: ByteArray): ByteArray {
        val nonce8 = ByteArray(8).also { rng.nextBytes(it) }
        val nonce12 = ByteArray(12).apply { System.arraycopy(nonce8, 0, this, 4, 8) }
        val cipher = chacha20Xor(key32, nonce12, plaintext, 0)
        return ByteArray(8 + cipher.size).apply {
            System.arraycopy(nonce8, 0, this, 0, 8)
            System.arraycopy(cipher, 0, this, 8, cipher.size)
        }
    }

    fun decodePacket(ciphertextWithNonce: ByteArray, key32: ByteArray): ByteArray {
        require(ciphertextWithNonce.size >= 8) { "Encrypted MISS payload shorter than 8-byte nonce" }
        val nonce12 = ByteArray(12).apply { System.arraycopy(ciphertextWithNonce, 0, this, 4, 8) }
        val body = ciphertextWithNonce.copyOfRange(8, ciphertextWithNonce.size)
        return chacha20Xor(key32, nonce12, body, 0)
    }

    internal fun clampX25519Scalar(k: ByteArray) {
        k[0] = (k[0].toInt() and 248).toByte()
        k[31] = ((k[31].toInt() and 127) or 64).toByte()
    }

    internal fun x25519ScalarMult(scalarBytes: ByteArray, uBytes: ByteArray): ByteArray {
        val k = scalarBytes.copyOf()
        clampX25519Scalar(k)
        val uClean = uBytes.copyOf()
        uClean[31] = (uClean[31].toInt() and 127).toByte()
        val u = decodeLe256(uClean).mod(P)

        var x1 = u
        var x2 = BigInteger.ONE
        var z2 = BigInteger.ZERO
        var x3 = u
        var z3 = BigInteger.ONE
        var swap = 0

        for (t in 254 downTo 0) {
            val kt = ((k[t ushr 3].toInt() ushr (t and 7)) and 1)
            swap = swap xor kt
            if (swap != 0) {
                val tx = x2; x2 = x3; x3 = tx
                val tz = z2; z2 = z3; z3 = tz
            }
            swap = kt

            val a = x2.add(z2).mod(P)
            val aa = a.multiply(a).mod(P)
            val b = x2.subtract(z2).mod(P)
            val bb = b.multiply(b).mod(P)
            val e = aa.subtract(bb).mod(P)
            val c = x3.add(z3).mod(P)
            val d = x3.subtract(z3).mod(P)
            val da = d.multiply(a).mod(P)
            val cb = c.multiply(b).mod(P)
            x3 = da.add(cb).mod(P).let { it.multiply(it).mod(P) }
            z3 = x1.multiply(da.subtract(cb).mod(P).let { it.multiply(it).mod(P) }).mod(P)
            x2 = aa.multiply(bb).mod(P)
            z2 = e.multiply(aa.add(A24.multiply(e).mod(P)).mod(P)).mod(P)
        }
        if (swap != 0) {
            val tx = x2; x2 = x3; x3 = tx
            val tz = z2; z2 = z3; z3 = tz
        }
        val res = x2.multiply(z2.modPow(P.subtract(BigInteger.TWO), P)).mod(P)
        return encodeLe256(res)
    }

    internal fun hsalsa20(key32: ByteArray, nonce16: ByteArray): ByteArray {
        val x = IntArray(16)
        x[0] = SIGMA[0]
        x[1] = le32(key32, 0)
        x[2] = le32(key32, 4)
        x[3] = le32(key32, 8)
        x[4] = le32(key32, 12)
        x[5] = SIGMA[1]
        x[6] = le32(nonce16, 0)
        x[7] = le32(nonce16, 4)
        x[8] = le32(nonce16, 8)
        x[9] = le32(nonce16, 12)
        x[10] = SIGMA[2]
        x[11] = le32(key32, 16)
        x[12] = le32(key32, 20)
        x[13] = le32(key32, 24)
        x[14] = le32(key32, 28)
        x[15] = SIGMA[3]

        fun qr(a: Int, b: Int, c: Int, d: Int) {
            x[b] = x[b] xor Integer.rotateLeft(x[a] + x[d], 7)
            x[c] = x[c] xor Integer.rotateLeft(x[b] + x[a], 9)
            x[d] = x[d] xor Integer.rotateLeft(x[c] + x[b], 13)
            x[a] = x[a] xor Integer.rotateLeft(x[d] + x[c], 18)
        }

        repeat(10) {
            qr(0, 4, 8, 12); qr(5, 9, 13, 1); qr(10, 14, 2, 6); qr(15, 3, 7, 11)
            qr(0, 1, 2, 3); qr(5, 6, 7, 4); qr(10, 11, 8, 9); qr(15, 12, 13, 14)
        }
        val out = ByteArray(32)
        val picked = intArrayOf(x[0], x[5], x[10], x[15], x[6], x[7], x[8], x[9])
        for (i in picked.indices) {
            putLe32(out, i * 4, picked[i])
        }
        return out
    }

    internal fun chacha20Xor(key32: ByteArray, nonce12: ByteArray, input: ByteArray, initialCounter: Int = 0): ByteArray {
        val out = ByteArray(input.size)
        val state = IntArray(16)
        val work = IntArray(16)
        val block = ByteArray(64)
        var counter = initialCounter
        var offset = 0

        state[0] = SIGMA[0]; state[1] = SIGMA[1]; state[2] = SIGMA[2]; state[3] = SIGMA[3]
        for (i in 0 until 8) state[4 + i] = le32(key32, i * 4)
        state[13] = le32(nonce12, 0)
        state[14] = le32(nonce12, 4)
        state[15] = le32(nonce12, 8)

        fun qr(a: Int, b: Int, c: Int, d: Int) {
            work[a] += work[b]; work[d] = Integer.rotateLeft(work[d] xor work[a], 16)
            work[c] += work[d]; work[b] = Integer.rotateLeft(work[b] xor work[c], 12)
            work[a] += work[b]; work[d] = Integer.rotateLeft(work[d] xor work[a], 8)
            work[c] += work[d]; work[b] = Integer.rotateLeft(work[b] xor work[c], 7)
        }

        while (offset < input.size) {
            state[12] = counter
            System.arraycopy(state, 0, work, 0, 16)
            repeat(10) {
                qr(0, 4, 8, 12); qr(1, 5, 9, 13); qr(2, 6, 10, 14); qr(3, 7, 11, 15)
                qr(0, 5, 10, 15); qr(1, 6, 11, 12); qr(2, 7, 8, 13); qr(3, 4, 9, 14)
            }
            for (i in 0 until 16) {
                putLe32(block, i * 4, work[i] + state[i])
            }
            val chunk = minOf(64, input.size - offset)
            for (i in 0 until chunk) {
                out[offset + i] = ((input[offset + i].toInt() xor block[i].toInt()) and 0xFF).toByte()
            }
            offset += chunk
            counter += 1
        }
        return out
    }

    private fun decodeLe256(bytes: ByteArray): BigInteger {
        val be = ByteArray(bytes.size)
        for (i in bytes.indices) be[bytes.size - 1 - i] = bytes[i]
        return BigInteger(1, be)
    }

    private fun encodeLe256(v: BigInteger): ByteArray {
        val be = v.toByteArray()
        val out = ByteArray(32)
        for (i in 0 until 32) {
            val beIdx = be.size - 1 - i
            out[i] = if (beIdx >= 0) be[beIdx] else 0
        }
        return out
    }

    private fun le32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun putLe32(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v ushr 8) and 0xFF).toByte()
        b[off + 2] = ((v ushr 16) and 0xFF).toByte()
        b[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    fun toHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) append(String.format("%02x", b.toInt() and 0xFF))
    }

    fun fromHex(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "Odd hex length: ${hex.length}" }
        return ByteArray(hex.length / 2) { idx ->
            hex.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
        }
    }
}

/**
 * Reassembles length-prefixed CS2 DRW packets per channel with bounded UDP sequence reordering.
 */
internal class Cs2DataChannel(
    private val maxReorderBuffer: Int,
    private val outputQueue: LinkedBlockingQueue<ByteArray>,
) {
    private var waitSeq: Int = 0
    private val reorderBuf = HashMap<Int, ByteArray>()
    private val streamBuf = ByteArrayOutputStream()
    private var pendingSize: Int = 0

    fun pushOrdered(data: ByteArray) {
        streamBuf.write(data)
        var arr = streamBuf.toByteArray()
        var offset = 0
        while (arr.size - offset >= 4) {
            if (pendingSize == 0) {
                pendingSize = ((arr[offset].toInt() and 0xFF) shl 24) or
                    ((arr[offset + 1].toInt() and 0xFF) shl 16) or
                    ((arr[offset + 2].toInt() and 0xFF) shl 8) or
                    (arr[offset + 3].toInt() and 0xFF)
                offset += 4
                if (pendingSize <= 0 || pendingSize > 4 * 1024 * 1024) {
                    // Resync cleanly on malformed length
                    pendingSize = 0
                    offset = arr.size
                    break
                }
            }
            if (arr.size - offset < pendingSize) break
            val msg = arr.copyOfRange(offset, offset + pendingSize)
            offset += pendingSize
            pendingSize = 0
            if (!outputQueue.offer(msg)) {
                // Drop oldest stale media frame to keep live stream low-latency
                outputQueue.poll()
                outputQueue.offer(msg)
            }
        }
        streamBuf.reset()
        if (offset < arr.size) {
            streamBuf.write(arr, offset, arr.size - offset)
        }
    }

    /**
     * Returns `>= 0` if packet was accepted/duplicate (caller MUST send UDP DRW_ACK),
     * or `-1` if out-of-order buffer is full (do not ACK so sender retransmits).
     */
    fun pushUdpSeq(seq: Int, data: ByteArray): Int {
        val diff = ((seq - waitSeq) and 0xFFFF).let { if (it >= 0x8000) it - 0x10000 else it }
        if (diff > 0) {
            if (maxReorderBuffer <= 0) return -1
            if (!reorderBuf.containsKey(seq)) {
                if (reorderBuf.size >= maxReorderBuffer) return -1
                reorderBuf[seq] = data.copyOf()
            }
            return 0
        }
        if (diff < 0) {
            return 0 // Duplicate historical seq; still ACK!
        }
        var processed = 0
        var cur: ByteArray? = data
        while (cur != null) {
            pushOrdered(cur)
            waitSeq = (waitSeq + 1) and 0xFFFF
            processed += 1
            cur = reorderBuf.remove(waitSeq)
        }
        return processed
    }
}

/**
 * Clean-room LAN CS2 transport (UDP discovery -> UDP or TCP data channel + keepalive + graceful close).
 */
class Cs2Transport private constructor(
    val isTcp: Boolean,
    val remoteHost: String,
    val remotePort: Int,
    private val tcpSocket: Socket?,
    private val tcpIn: DataInputStream?,
    private val udpSocket: DatagramSocket?,
    private val remoteInet: InetAddress,
) : Closeable {
    val protocolName: String get() = if (isTcp) "cs2+tcp" else "cs2+udp"

    private val closed = AtomicBoolean(false)
    private val writeLock = ReentrantLock()
    private val cmdSeq = AtomicInteger(0)
    private val cmdAckQueue = ArrayBlockingQueue<Unit>(8)

    private val cmdQueue = LinkedBlockingQueue<ByteArray>(32)
    private val mediaQueue = LinkedBlockingQueue<ByteArray>(128)
    private val ch0 = Cs2DataChannel(maxReorderBuffer = 0, outputQueue = cmdQueue)
    private val ch2 = Cs2DataChannel(maxReorderBuffer = 250, outputQueue = mediaQueue)
    private val ch3 = Cs2DataChannel(maxReorderBuffer = 250, outputQueue = mediaQueue)

    @Volatile
    private var workerError: Throwable? = null

    private val workerThread = Thread({ runReaderLoop() }, "miloco-cs2-$remoteHost").apply {
        isDaemon = true
        start()
    }

    private fun runReaderLoop() {
        var nextPingMs = System.currentTimeMillis() + 1_000L
        val udpBuf = ByteArray(1600)
        try {
            while (!closed.get()) {
                val frame = readRawFrame(udpBuf) ?: continue
                if (frame.size < 4) continue
                when (frame[1].toInt() and 0xFF) {
                    MSG_DRW -> {
                        if (frame.size < 8) continue
                        val ch = frame[5].toInt() and 0xFF
                        val channel = when (ch) {
                            0 -> ch0
                            2 -> ch2
                            3 -> ch3
                            else -> null
                        }
                        val now = System.currentTimeMillis()
                        if (now >= nextPingMs) {
                            sendRawFrame(PING_FRAME)
                            nextPingMs = now + 1_000L
                        }
                        val payload = frame.copyOfRange(8, frame.size)
                        if (isTcp) {
                            channel?.pushOrdered(payload)
                        } else {
                            val seqHi = frame[6]
                            val seqLo = frame[7]
                            val seq = ((seqHi.toInt() and 0xFF) shl 8) or (seqLo.toInt() and 0xFF)
                            val pushed = channel?.pushUdpSeq(seq, payload) ?: 0
                            if (pushed >= 0) {
                                sendRawFrame(
                                    byteArrayOf(
                                        MAGIC.toByte(),
                                        MSG_DRW_ACK.toByte(),
                                        0,
                                        6,
                                        MAGIC_DRW.toByte(),
                                        ch.toByte(),
                                        0,
                                        1,
                                        seqHi,
                                        seqLo,
                                    ),
                                )
                            }
                        }
                    }

                    MSG_PING -> sendRawFrame(PONG_FRAME)
                    MSG_DRW_ACK -> cmdAckQueue.offer(Unit)
                    MSG_CLOSE -> {
                        workerError = EOFException("CS2 peer sent CLOSE")
                        break
                    }
                    else -> Unit
                }
            }
        } catch (t: Throwable) {
            if (!closed.get()) {
                workerError = t
            }
        } finally {
            closed.set(true)
        }
    }

    private fun readRawFrame(udpBuf: ByteArray): ByteArray? {
        return if (isTcp) {
            val inp = tcpIn ?: throw EOFException("TCP input missing")
            val hdr = ByteArray(8)
            inp.readFully(hdr)
            val len = ((hdr[0].toInt() and 0xFF) shl 8) or (hdr[1].toInt() and 0xFF)
            if (len <= 0 || len > 65_535) throw IOException("Invalid CS2 TCP frame length: $len")
            ByteArray(len).also { inp.readFully(it) }
        } else {
            val sock = udpSocket ?: throw EOFException("UDP socket missing")
            val pkt = DatagramPacket(udpBuf, udpBuf.size)
            try {
                sock.receive(pkt)
            } catch (_: SocketTimeoutException) {
                return null
            }
            if (pkt.address != remoteInet || pkt.length < 4) return null
            udpBuf.copyOf(pkt.length)
        }
    }

    private fun sendRawFrame(raw: ByteArray) {
        writeLock.withLock {
            if (isTcp) {
                val out = tcpSocket?.getOutputStream() ?: throw IOException("TCP socket closed")
                val wrapped = ByteArray(8 + raw.size)
                wrapped[0] = ((raw.size ushr 8) and 0xFF).toByte()
                wrapped[1] = (raw.size and 0xFF).toByte()
                wrapped[2] = MAGIC_TCP.toByte()
                System.arraycopy(raw, 0, wrapped, 8, raw.size)
                out.write(wrapped)
                out.flush()
            } else {
                val sock = udpSocket ?: throw IOException("UDP socket closed")
                sock.send(DatagramPacket(raw, raw.size, remoteInet, remotePort))
            }
        }
    }

    fun writeCommand(cmd: Int, payload: ByteArray) {
        val seq = cmdSeq.getAndIncrement() and 0xFFFF
        val req = marshalCommand(channel = 0, seq = seq, cmd = cmd, payload = payload)
        if (isTcp) {
            sendRawFrame(req)
            return
        }
        cmdAckQueue.clear()
        repeat(5) {
            sendRawFrame(req)
            if (cmdAckQueue.poll(1_000L, TimeUnit.MILLISECONDS) != null) return
        }
        throw IOException("CS2 UDP command 0x${cmd.toString(16)} not acknowledged")
    }

    fun readCommand(timeoutMs: Long = 5_000L): Pair<Int, ByteArray> {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val buf = cmdQueue.poll(250L, TimeUnit.MILLISECONDS)
            if (buf != null) {
                if (buf.size < 4) throw IOException("CS2 command response too short: ${buf.size}")
                val cmd = ByteBuffer.wrap(buf, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
                return cmd to buf.copyOfRange(4, buf.size)
            }
            if (closed.get()) break
        }
        throw workerError ?: SocketTimeoutException("CS2 command response timed out")
    }

    fun readMediaRawPacket(timeoutMs: Long = 8_000L): ByteArray {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val buf = mediaQueue.poll(250L, TimeUnit.MILLISECONDS)
            if (buf != null) return buf
            if (closed.get()) break
        }
        throw workerError ?: SocketTimeoutException("CS2 media read timed out")
    }

    fun isClosed(): Boolean = closed.get()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Always send CS2 CLOSE (0xF0) so camera frees its limited streaming slot immediately!
        runCatching { sendRawFrame(CLOSE_FRAME) }
        runCatching { tcpSocket?.close() }
        runCatching { udpSocket?.close() }
        workerThread.interrupt()
    }

    companion object {
        private const val MAGIC = 0xF1
        private const val MAGIC_DRW = 0xD1
        private const val MAGIC_TCP = 0x68
        private const val MSG_LAN_SEARCH = 0x30
        private const val MSG_PUNCH_PKT = 0x41
        private const val MSG_P2P_RDY_UDP = 0x42
        private const val MSG_P2P_RDY_TCP = 0x43
        private const val MSG_DRW = 0xD0
        private const val MSG_DRW_ACK = 0xD1
        private const val MSG_PING = 0xE0
        private const val MSG_PONG = 0xE1
        private const val MSG_CLOSE = 0xF0

        private val LAN_SEARCH_FRAME = byteArrayOf(MAGIC.toByte(), MSG_LAN_SEARCH.toByte(), 0, 0)
        private val PING_FRAME = byteArrayOf(MAGIC.toByte(), MSG_PING.toByte(), 0, 0)
        private val PONG_FRAME = byteArrayOf(MAGIC.toByte(), MSG_PONG.toByte(), 0, 0)
        private val CLOSE_FRAME = byteArrayOf(MAGIC.toByte(), MSG_CLOSE.toByte(), 0, 0)

        fun dial(host: String, handshakeTimeoutMs: Long = 5_000L): Cs2Transport {
            val remoteInet = InetAddress.getByName(host)
            val udp = DatagramSocket()
            udp.soTimeout = 700
            try {
                val deadline = System.currentTimeMillis() + handshakeTimeoutMs
                val rxBuf = ByteArray(1500)
                var punchBytes: ByteArray? = null
                var sessionPort = 32108

                while (System.currentTimeMillis() < deadline && punchBytes == null) {
                    udp.send(DatagramPacket(LAN_SEARCH_FRAME, LAN_SEARCH_FRAME.size, remoteInet, 32108))
                    val pkt = DatagramPacket(rxBuf, rxBuf.size)
                    try {
                        udp.receive(pkt)
                        if (pkt.address == remoteInet && pkt.length >= 16 && (rxBuf[1].toInt() and 0xFF) == MSG_PUNCH_PKT) {
                            punchBytes = rxBuf.copyOf(pkt.length)
                            sessionPort = pkt.port
                        }
                    } catch (_: SocketTimeoutException) {
                        // retry search
                    }
                }
                val punch = punchBytes ?: throw IOException("CS2 LAN discovery timed out for $host:32108")

                var readyType = -1
                while (System.currentTimeMillis() < deadline && readyType == -1) {
                    udp.send(DatagramPacket(punch, punch.size, remoteInet, sessionPort))
                    val pkt = DatagramPacket(rxBuf, rxBuf.size)
                    try {
                        udp.receive(pkt)
                        if (pkt.address == remoteInet && pkt.length >= 16) {
                            val t = rxBuf[1].toInt() and 0xFF
                            if (t == MSG_P2P_RDY_UDP || t == MSG_P2P_RDY_TCP) {
                                readyType = t
                                sessionPort = pkt.port
                            }
                        }
                    } catch (_: SocketTimeoutException) {
                        // retry punch
                    }
                }
                if (readyType == -1) throw IOException("CS2 P2P_RDY handshake timed out for $host:$sessionPort")

                if (readyType == MSG_P2P_RDY_TCP) {
                    udp.close()
                    val tcp = Socket()
                    tcp.connect(InetSocketAddress(remoteInet, sessionPort), 3_500)
                    tcp.soTimeout = 10_000
                    tcp.tcpNoDelay = true
                    val din = DataInputStream(BufferedInputStream(tcp.getInputStream(), 32_768))
                    return Cs2Transport(
                        isTcp = true,
                        remoteHost = host,
                        remotePort = sessionPort,
                        tcpSocket = tcp,
                        tcpIn = din,
                        udpSocket = null,
                        remoteInet = remoteInet,
                    )
                }

                udp.soTimeout = 1_000
                return Cs2Transport(
                    isTcp = false,
                    remoteHost = host,
                    remotePort = sessionPort,
                    tcpSocket = null,
                    tcpIn = null,
                    udpSocket = udp,
                    remoteInet = remoteInet,
                )
            } catch (t: Throwable) {
                runCatching { udp.close() }
                throw t
            }
        }

        internal fun marshalCommand(channel: Int, seq: Int, cmd: Int, payload: ByteArray): ByteArray {
            val sz = payload.size
            val out = ByteBuffer.allocate(16 + sz).order(ByteOrder.BIG_ENDIAN)
            out.put(MAGIC.toByte())
            out.put(MSG_DRW.toByte())
            out.putShort((12 + sz).toShort())
            out.put(MAGIC_DRW.toByte())
            out.put(channel.toByte())
            out.putShort(seq.toShort())
            out.putInt(4 + sz)
            out.putInt(cmd)
            out.put(payload)
            return out.array()
        }
    }
}

/**
 * Clean-room pure-Kotlin Xiaomi MISS media session (`cs2+tcp` / `cs2+udp`, H.265/H.264 + Opus/PCMA).
 */
class MiotMissCameraSession private constructor(
    private val transport: Cs2Transport,
    private val sharedKey: ByteArray,
    val model: String,
) : Closeable {
    val protocolName: String get() = transport.protocolName

    private val closed = AtomicBoolean(false)

    fun startMedia(videoQuality: Int = 2, enableAudio: Boolean = true) {
        val audioFlag = if (enableAudio) 1 else 0
        val json = """{"videoquality":$videoQuality,"enableaudio":$audioFlag}""".toByteArray(Charsets.UTF_8)
        val plain = ByteBuffer.allocate(4 + json.size).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(CMD_VIDEO_START)
            put(json)
        }.array()
        val encoded = MissCrypto.encodePacket(plain, sharedKey)
        transport.writeCommand(CMD_ENCODED, encoded)
    }

    fun stopMedia() {
        val plain = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(CMD_VIDEO_STOP).array()
        runCatching {
            transport.writeCommand(CMD_ENCODED, MissCrypto.encodePacket(plain, sharedKey))
        }
    }

    fun readMediaPacket(timeoutMs: Long = 8_000L): MissMediaPacket {
        val raw = transport.readMediaRawPacket(timeoutMs)
        if (raw.size < MEDIA_HDR_SIZE + 8) {
            throw IOException("MISS media packet too small: ${raw.size}")
        }
        val hdr = ByteBuffer.wrap(raw, 0, MEDIA_HDR_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        hdr.int // length
        val codecId = hdr.int
        val seq = hdr.int.toLong() and 0xFFFFFFFFL
        val flags = hdr.int
        val ts = hdr.long
        val cipherBody = raw.copyOfRange(MEDIA_HDR_SIZE, raw.size)
        val plainPayload = MissCrypto.decodePacket(cipherBody, sharedKey)
        return MissMediaPacket(
            codecId = codecId,
            sequence = seq,
            flags = flags,
            timestampMs = ts,
            payload = plainPayload,
        )
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        stopMedia()
        transport.close()
    }

    companion object {
        private const val CMD_AUTH_REQ = 0x100
        private const val CMD_VIDEO_START = 0x102
        private const val CMD_VIDEO_STOP = 0x103
        private const val CMD_ENCODED = 0x1001
        private const val MEDIA_HDR_SIZE = 32

        fun connect(
            localIp: String,
            model: String,
            keyPair: MissCrypto.KeyPair,
            vendorCreds: MissVendorCredentials,
            handshakeTimeoutMs: Long = 5_000L,
        ): MiotMissCameraSession {
            require(vendorCreds.vendorId == 4) {
                "当前仅支持 CS2 厂商协议 (vendor=4)，收到 vendor=${vendorCreds.vendorId}"
            }
            val sharedKey = MissCrypto.computeSharedKey(vendorCreds.devicePublicKeyHex, keyPair.privateKey)
            val transport = Cs2Transport.dial(localIp, handshakeTimeoutMs)
            try {
                val authPayload = """{"public_key":"${keyPair.publicKeyHex}","sign":"${vendorCreds.signHex}","uuid":"","support_encrypt":0}"""
                    .toByteArray(Charsets.UTF_8)
                transport.writeCommand(CMD_AUTH_REQ, authPayload)
                val (_, respData) = transport.readCommand(5_000L)
                val respText = String(respData, Charsets.UTF_8)
                if (!respText.contains("\"result\":\"success\"")) {
                    throw IOException("MISS camera auth rejected: $respText")
                }
                return MiotMissCameraSession(transport, sharedKey, model)
            } catch (t: Throwable) {
                runCatching { transport.close() }
                throw t
            }
        }
    }
}

/**
 * Pure-Kotlin Annex-B NALU scanner supporting BOTH H.265/HEVC (VPS=32, SPS=33, PPS=34, IRAP 16..21 incl. CRA_NUT=21)
 * and H.264/AVC (SPS=7, PPS=8, IDR=5), producing self-contained decodable keyframe bundles.
 */
class AnnexBKeyframeExtractor {
    private var lastCodecId: Int = 0
    private var vps: ByteArray? = null
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null

    fun ingest(codecId: Int, annexBPayload: ByteArray, nowMs: Long = System.currentTimeMillis()): AnnexBKeyframeBundle? {
        if (codecId != lastCodecId) {
            lastCodecId = codecId
            vps = null; sps = null; pps = null
        }
        val nalus = splitAnnexBNalus(annexBPayload)
        if (nalus.isEmpty()) return null

        var hasKeyframe = false
        val frameNalus = ArrayList<ByteArray>()
        for (nalu in nalus) {
            if (nalu.isEmpty()) continue
            when (codecId) {
                MissMediaPacket.CODEC_H265 -> {
                    val naluType = (nalu[0].toInt() ushr 1) and 0x3F
                    when (naluType) {
                        32 -> vps = nalu
                        33 -> sps = nalu
                        34 -> pps = nalu
                        in 16..21 -> { // BLA(16..18), IDR_W_RADL(19), IDR_N_LP(20), CRA_NUT(21)
                            hasKeyframe = true
                            frameNalus.add(nalu)
                        }
                    }
                }

                MissMediaPacket.CODEC_H264 -> {
                    val naluType = nalu[0].toInt() and 0x1F
                    when (naluType) {
                        7 -> sps = nalu
                        8 -> pps = nalu
                        5 -> { // IDR
                            hasKeyframe = true
                            frameNalus.add(nalu)
                        }
                    }
                }
            }
        }
        if (!hasKeyframe) return null

        val out = ByteArrayOutputStream(annexBPayload.size + 128)
        fun writeNalu(n: ByteArray?) {
            if (n == null || n.isEmpty()) return
            out.write(START_CODE)
            out.write(n)
        }
        if (codecId == MissMediaPacket.CODEC_H265) {
            if (sps == null || pps == null) return null
            writeNalu(vps)
            writeNalu(sps)
            writeNalu(pps)
        } else {
            if (sps == null || pps == null) return null
            writeNalu(sps)
            writeNalu(pps)
        }
        for (n in frameNalus) writeNalu(n)
        return AnnexBKeyframeBundle(codecId = codecId, annexBBytes = out.toByteArray(), capturedAtMs = nowMs)
    }

    companion object {
        private val START_CODE = byteArrayOf(0, 0, 0, 1)

        internal fun splitAnnexBNalus(data: ByteArray): List<ByteArray> {
            val starts = ArrayList<Pair<Int, Int>>() // (startCodePos, payloadPos)
            var i = 0
            while (i + 2 < data.size) {
                if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                    if (data[i + 2].toInt() == 1) {
                        starts.add(i to (i + 3))
                        i += 3
                        continue
                    } else if (i + 3 < data.size && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) {
                        starts.add(i to (i + 4))
                        i += 4
                        continue
                    }
                }
                i += 1
            }
            if (starts.isEmpty()) return emptyList()
            val result = ArrayList<ByteArray>(starts.size)
            for (idx in starts.indices) {
                val bodyStart = starts[idx].second
                val bodyEnd = if (idx + 1 < starts.size) starts[idx + 1].first else data.size
                if (bodyEnd > bodyStart) {
                    result.add(data.copyOfRange(bodyStart, bodyEnd))
                }
            }
            return result
        }
    }
}

/**
 * RFC 7845 OggOpus page muxer (48kHz granule position, exact Ogg CRC-32) for feeding raw Xiaomi MISS Opus packets
 * into low-latency `ffmpeg` or cross-platform Opus decoders.
 */
class OggOpusMuxer(
    private val channels: Int = 1,
    private val inputSampleRate: Int = 16_000,
    private val serialNumber: Int = 0x4D494C4F,
) {
    private var pageSeq: Int = 0
    private var granulePos48k: Long = 0L

    fun buildHeaderPages(): ByteArray {
        val opusHead = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusHead".toByteArray(Charsets.US_ASCII))
            put(1.toByte()) // version
            put(channels.toByte())
            putShort(312.toShort()) // pre-skip
            putInt(inputSampleRate)
            putShort(0.toShort()) // output gain
            put(0.toByte()) // channel mapping family 0
        }.array()
        val vendor = "miloco".toByteArray(Charsets.US_ASCII)
        val opusTags = ByteBuffer.allocate(8 + 4 + vendor.size + 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusTags".toByteArray(Charsets.US_ASCII))
            putInt(vendor.size)
            put(vendor)
            putInt(0)
        }.array()
        val p0 = buildPage(opusHead, granule = 0L, headerType = 0x02)
        val p1 = buildPage(opusTags, granule = 0L, headerType = 0x00)
        return p0 + p1
    }

    fun buildAudioPage(opusPacket: ByteArray, durationMs: Int = 40, eos: Boolean = false): ByteArray {
        granulePos48k += (48L * durationMs)
        return buildPage(opusPacket, granule = granulePos48k, headerType = if (eos) 0x04 else 0x00)
    }

    private fun buildPage(payload: ByteArray, granule: Long, headerType: Int): ByteArray {
        val segs = ByteArrayOutputStream()
        var rem = payload.size
        while (rem >= 255) {
            segs.write(255)
            rem -= 255
        }
        segs.write(rem)
        val segBytes = segs.toByteArray()

        val page = ByteArray(27 + segBytes.size + payload.size)
        val bb = ByteBuffer.wrap(page).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("OggS".toByteArray(Charsets.US_ASCII))
        bb.put(0.toByte())
        bb.put(headerType.toByte())
        bb.putLong(granule)
        bb.putInt(serialNumber)
        bb.putInt(pageSeq++)
        bb.putInt(0) // CRC placeholder
        bb.put(segBytes.size.toByte())
        bb.put(segBytes)
        bb.put(payload)

        val crc = oggCrc32(page)
        ByteBuffer.wrap(page, 22, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(crc)
        return page
    }

    companion object {
        private val CRC_TABLE: IntArray = IntArray(256) { i ->
            var r = i shl 24
            repeat(8) {
                r = if ((r and Int.MIN_VALUE) != 0) (r shl 1) xor 0x04C11DB7 else (r shl 1)
            }
            r
        }

        internal fun oggCrc32(data: ByteArray): Int {
            var crc = 0
            for (b in data) {
                crc = (crc shl 8) xor CRC_TABLE[((crc ushr 24) xor (b.toInt() and 0xFF)) and 0xFF]
            }
            return crc
        }
    }
}

/**
 * Pure-Kotlin ITU-T G.711 A-law (`PCMA`, `codecId=1027`) decoder to 16-bit LE PCM (zero subprocess overhead).
 */
object G711ALawDecoder {
    private val ALAW_TABLE: ShortArray = ShortArray(256) { idx ->
        val a = idx xor 0x55
        var t = (a and 0x0F) shl 4
        val seg = (a and 0x70) ushr 4
        t = when (seg) {
            0 -> t + 8
            1 -> t + 0x108
            else -> (t + 0x108) shl (seg - 1)
        }
        (if ((a and 0x80) != 0) t else -t).toShort()
    }

    fun decodeToPcm16Le(alawBytes: ByteArray): ByteArray {
        val out = ByteArray(alawBytes.size * 2)
        for (i in alawBytes.indices) {
            val s = ALAW_TABLE[alawBytes[i].toInt() and 0xFF].toInt()
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        return out
    }
}
