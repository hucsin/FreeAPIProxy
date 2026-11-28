package com.freeapi.proxy.zerotier

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocketFactory

/**
 * 在 [ZtOutboundSocket]（ZeroTier TCP）上架一层 TLS。
 *
 * 为什么需要它 —— 标准 `SSLSocketFactory.createSocket(Socket, host, port, autoClose)`
 * 要求底层是 `java.net.Socket`，而 `ZeroTierSocket` 不是它的子类，传不进去。
 * 只能退一步，用 `SSLEngine` 自己驱动 TLS 状态机，把加密/解密后的字节
 * 手动塞进底层 TCP 流。
 *
 * ## SSLEngine 的工作方式（简述）
 *
 * ```
 * 应用明文  →  wrap()  →  密文  →  底层 socket 输出流  →  网络
 * 应用明文  ← unwrap() ←  密文  ←  底层 socket 输入流  ←  网络
 * ```
 *
 * 两边都有自己的 ByteBuffer。wrap 相对简单（你给明文，它吐密文）；
 * unwrap 麻烦（你喂多少密文它都可能不够，需要循环读底层直到产出明文）。
 *
 * ## 与 `SSLSocket` 的差异
 *
 * - 没有 `setSoTimeout` / `shutdownOutput` 等 socket 语义——
 *   这些由底层 [ZtOutboundSocket] 自己管。
 * - 只支持最基本的「建连 → 双向流 → 关闭」，足够 HTTP/1.1 代理使用。
 * - 主机名校验（HTTPS endpoint identification）需要手动开。
 */
class ZtTlsSocket(
    private val transport: ZtOutboundSocket,
    private val host: String,
    private val port: Int,
) {
    private val engine: SSLEngine
    private val peerAppData: ByteBuffer   // 解密后的应用数据（读出来的明文）
    private val peerNetData: ByteBuffer   // 从网络读到的密文
    private val myAppData: ByteBuffer     // 待加密的应用数据（要发出去的明文）
    private val myNetData: ByteBuffer     // 加密后的网络数据（要发出去的密文）

    val inputStream: InputStream
    val outputStream: OutputStream

    init {
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        // SSLEngine 不能直接从 SSLSocketFactory 创建，得用 SSLContext
        val ctx = javax.net.ssl.SSLContext.getInstance("TLS")
        ctx.init(null, null, null)  // 用系统默认的信任管理器、密钥管理器
        engine = ctx.createSSLEngine(host, port)
        engine.useClientMode = true

        // 只启用 TLS 1.2 / 1.3，与 RawForwarder 里的 SSLSocket 配置对齐
        runCatching {
            val p = engine.sslParameters
            p.protocols = arrayOf("TLSv1.3", "TLSv1.2")
            p.endpointIdentificationAlgorithm = "HTTPS"  // 主机名校验
            engine.sslParameters = p
        }

        val session: SSLSession = engine.session
        val appBufSize = session.applicationBufferSize
        val netBufSize = session.packetBufferSize

        peerAppData = ByteBuffer.allocate(appBufSize)
        peerNetData = ByteBuffer.allocate(netBufSize)
        myAppData = ByteBuffer.allocate(appBufSize)
        myNetData = ByteBuffer.allocate(netBufSize)

        // 先做握手
        doHandshake()

        inputStream = TlsInputStream()
        outputStream = TlsOutputStream()
    }

    // -----------------------------------------------------------------------
    // 握手
    // -----------------------------------------------------------------------

    private fun doHandshake() {
        engine.beginHandshake()
        var hs = engine.handshakeStatus

        while (hs != SSLEngineResult.HandshakeStatus.FINISHED &&
            hs != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING
        ) {
            when (hs) {
                SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                    // 引擎需要发数据出去：把空明文 wrap 成握手消息，写到底层
                    myAppData.clear()
                    myNetData.clear()
                    val result = engine.wrap(myAppData, myNetData)
                    checkResult(result)
                    myNetData.flip()
                    transport.outputStream.write(
                        myNetData.array(), myNetData.position(), myNetData.remaining()
                    )
                    transport.outputStream.flush()
                    myNetData.compact()
                    hs = result.handshakeStatus
                }

                SSLEngineResult.HandshakeStatus.NEED_UNWRAP -> {
                    // 引擎需要读数据：从底层读一些密文，喂给 unwrap
                    // 可能需要读多轮才能产出一条完整的握手消息
                    var progressed = false
                    while (true) {
                        peerAppData.clear()
                        val result = engine.unwrap(peerNetData, peerAppData)
                        checkResult(result)
                        hs = result.handshakeStatus

                        if (result.status == SSLEngineResult.Status.OK) {
                            progressed = true
                            break
                        }
                        if (result.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                            // 密文不够，再读一些底层数据
                            if (peerNetData.remaining() == 0) {
                                // 缓冲区满了还不够？扩容再试
                                if (peerNetData.capacity() < engine.session.packetBufferSize * 2) {
                                    val bigger = ByteBuffer.allocate(engine.session.packetBufferSize * 2)
                                    peerNetData.flip()
                                    bigger.put(peerNetData)
                                    // 重新赋值给局部变量没用，因为我们用的是属性
                                    // 这里用反射/拷贝的方式太麻烦，改为：
                                    // 如果 position() == 0 且 remaining() == capacity()，
                                    // 说明缓冲区满了但还是 UNDERFLOW，这是异常情况
                                    throw IOException(
                                        "TLS handshake buffer underflow: need bigger buffer " +
                                            "(${peerNetData.capacity()} bytes)"
                                    )
                                }
                            }
                            fillFromTransport()
                            progressed = true
                            // 继续循环，再 unwrap 一次
                        } else {
                            break
                        }
                    }
                    if (!progressed) {
                        throw IOException("TLS handshake stalled: $hs")
                    }
                }

                SSLEngineResult.HandshakeStatus.NEED_TASK -> {
                    // 有耗时任务（如证书验证）要跑，跑掉再查状态
                    var task: Runnable?
                    while (engine.delegatedTask.also { task = it } != null) {
                        task!!.run()
                    }
                    hs = engine.handshakeStatus
                }

                else -> break
            }
        }
    }

    private fun checkResult(result: SSLEngineResult) {
        when (result.status) {
            SSLEngineResult.Status.BUFFER_OVERFLOW ->
                throw IOException("TLS buffer overflow (app=${result.bytesProduced()})")
            SSLEngineResult.Status.CLOSED ->
                throw IOException("TLS closed during handshake")
            else -> Unit
        }
    }

    /** 从底层传输层读一些数据到 peerNetData。 */
    private fun fillFromTransport() {
        val arr = ByteArray(4096)
        val n = transport.inputStream.read(arr)
        if (n < 0) throw IOException("TLS: transport EOF during handshake")
        peerNetData.put(arr, 0, n)
    }

    // -----------------------------------------------------------------------
    // 输入流（解密读）
    // -----------------------------------------------------------------------

    private inner class TlsInputStream : InputStream() {
        private val oneByte = ByteArray(1)

        override fun read(): Int {
            val n = read(oneByte, 0, 1)
            return if (n < 0) -1 else oneByte[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            // 如果 peerAppData 里还有上次解密剩的明文，先直接给
            peerAppData.flip()
            if (peerAppData.hasRemaining()) {
                val n = minOf(len, peerAppData.remaining())
                peerAppData.get(b, off, n)
                peerAppData.compact()
                return n
            }
            peerAppData.compact()

            // 没缓存了，从底层读密文，喂给 unwrap，直到产出明文或 EOF
            while (true) {
                val result = try {
                    engine.unwrap(peerNetData, peerAppData)
                } catch (t: Throwable) {
                    throw IOException("TLS unwrap failed: ${t.message}", t)
                }

                when (result.status) {
                    SSLEngineResult.Status.OK -> {
                        if (peerAppData.position() > 0) {
                            peerAppData.flip()
                            val n = minOf(len, peerAppData.remaining())
                            peerAppData.get(b, off, n)
                            peerAppData.compact()
                            return n
                        }
                        // 可能是握手更新，继续
                        if (result.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_WRAP ||
                            result.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_UNWRAP ||
                            result.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_TASK
                        ) {
                            handlePostHandshake(result.handshakeStatus)
                            continue
                        }
                    }

                    SSLEngineResult.Status.BUFFER_UNDERFLOW -> {
                        // 密文不够，从底层再读一点
                        val arr = ByteArray(4096)
                        val n = transport.inputStream.read(arr)
                        if (n < 0) {
                            // 底层已经 EOF，而且密文缓冲区里也凑不出完整记录了
                            // 尝试把剩余数据解一下，如果还是 UNDERFLOW 就返回 EOF
                            if (peerNetData.position() == 0) return -1
                            // 可能是异常关闭（没有 close_notify）
                            return -1
                        }
                        peerNetData.put(arr, 0, n)
                        // 继续循环再 unwrap
                    }

                    SSLEngineResult.Status.BUFFER_OVERFLOW -> {
                        // 明文缓冲区不够，先把现有数据返回
                        peerAppData.flip()
                        if (peerAppData.hasRemaining()) {
                            val n = minOf(len, peerAppData.remaining())
                            peerAppData.get(b, off, n)
                            peerAppData.compact()
                            return n
                        }
                        throw IOException("TLS app buffer overflow")
                    }

                    SSLEngineResult.Status.CLOSED -> {
                        return -1
                    }
                }
            }
        }

        override fun available(): Int {
            peerAppData.flip()
            val n = peerAppData.remaining()
            peerAppData.compact()
            return n
        }
    }

    // -----------------------------------------------------------------------
    // 输出流（加密写）
    // -----------------------------------------------------------------------

    private inner class TlsOutputStream : OutputStream() {
        private val oneByte = ByteArray(1)

        override fun write(b: Int) {
            oneByte[0] = b.toByte()
            write(oneByte, 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len == 0) return
            var offset = off
            var remaining = len

            while (remaining > 0) {
                val chunk = minOf(remaining, myAppData.remaining())
                if (chunk == 0) {
                    // myAppData 满了，先 flush 掉
                    flushAppData()
                    continue
                }
                myAppData.put(b, offset, chunk)
                offset += chunk
                remaining -= chunk
            }
        }

        override fun flush() {
            flushAppData()
            transport.outputStream.flush()
        }

        private fun flushAppData() {
            if (myAppData.position() == 0) return
            myAppData.flip()

            while (myAppData.hasRemaining()) {
                myNetData.clear()
                val result = engine.wrap(myAppData, myNetData)
                checkResult(result)
                myNetData.flip()
                transport.outputStream.write(
                    myNetData.array(), myNetData.position(), myNetData.remaining()
                )
                myNetData.compact()
            }

            myAppData.clear()
        }
    }

    // -----------------------------------------------------------------------
    // 握手后处理（renegotiation 等）
    // -----------------------------------------------------------------------

    private fun handlePostHandshake(status: SSLEngineResult.HandshakeStatus) {
        var hs = status
        while (hs != SSLEngineResult.HandshakeStatus.FINISHED &&
            hs != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING
        ) {
            when (hs) {
                SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                    myAppData.clear()
                    myNetData.clear()
                    val result = engine.wrap(myAppData, myNetData)
                    myNetData.flip()
                    transport.outputStream.write(
                        myNetData.array(), myNetData.position(), myNetData.remaining()
                    )
                    transport.outputStream.flush()
                    myNetData.compact()
                    hs = result.handshakeStatus
                }
                SSLEngineResult.HandshakeStatus.NEED_UNWRAP -> {
                    fillFromTransport()
                    peerAppData.clear()
                    val result = engine.unwrap(peerNetData, peerAppData)
                    hs = result.handshakeStatus
                }
                SSLEngineResult.HandshakeStatus.NEED_TASK -> {
                    var task: Runnable?
                    while (engine.delegatedTask.also { task = it } != null) {
                        task!!.run()
                    }
                    hs = engine.handshakeStatus
                }
                else -> break
            }
        }
    }

    // -----------------------------------------------------------------------
    // 关闭
    // -----------------------------------------------------------------------

    fun close() {
        runCatching { outputStream.flush() }
        runCatching {
            engine.closeOutbound()
            // 发 close_notify
            myAppData.clear()
            myNetData.clear()
            val result = engine.wrap(myAppData, myNetData)
            myNetData.flip()
            if (myNetData.hasRemaining()) {
                transport.outputStream.write(
                    myNetData.array(), myNetData.position(), myNetData.remaining()
                )
                transport.outputStream.flush()
            }
        }
        transport.close()
    }

    val remoteLabel: String get() = transport.remoteLabel
}
