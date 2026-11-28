package com.freeapi.proxy.core

import com.freeapi.proxy.ProxyConfig
import com.freeapi.proxy.zerotier.ZeroTierRuntime
import com.freeapi.proxy.zerotier.ZtOutboundSocket
import com.freeapi.proxy.zerotier.ZtTlsSocket
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * 响应头还没发给客户端就失败 → 可以安全降级到 fetch 路径。
 * 对齐 node 里 `forwardViaSocket` 抛错后回退 `forwardViaFetch` 的语义。
 */
class PreResponseFailure(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * 上游连接的轻量抽象：输入流 + 输出流 + 关闭动作 + 可选的读超时设置。
 *
 * 为什么需要它 —— 系统 `Socket` 与 ZeroTier 出站（[ZtOutboundSocket] /
 * [ZtTlsSocket]）没有公共父类，但转发逻辑对它们的使用方式完全一样：
 * 往输出流写请求、从输入流读响应。用这个接口把差异屏蔽在「建连」这一步。
 */
private class UpstreamConn(
    val input: InputStream,
    val output: OutputStream,
    private val closer: Closeable,
    /** 设置读超时（毫秒）；null 表示不支持（ZeroTier 侧即如此） */
    private val timeoutSetter: ((Int) -> Unit)? = null,
    /** 半关闭输出；null 表示不支持 */
    private val halfCloser: (() -> Unit)? = null,
    val transportLabel: String,
) {
    fun setReadTimeout(ms: Int) {
        timeoutSetter?.invoke(ms)
    }

    fun shutdownOutput() {
        halfCloser?.invoke()
    }

    fun close() {
        runCatching { closer.close() }
    }
}

/**
 * Socket 直连转发（对应 node 的 socket 模式）。
 *
 * 与 node 的差别：node 复用 node:http/https 客户端完成协议，这里手写 HTTP/1.1
 * 请求行与头块，并对响应自己做分帧，因此能做到真正的「流式不透支内存」。
 * TLS 走 Android 系统栈（Conscrypt），与 Chrome 同源，指纹上比裸 TCP 库更自然。
 *
 * ## ZeroTier 出站
 *
 * 目标在 ZeroTier 网络内时，改用 [ZtOutboundSocket]（+ [ZtTlsSocket] 套 TLS）
 * 走 ZeroTier 虚拟网络，不经过系统协议栈。路由判断见
 * [ZeroTierRuntime.shouldRouteViaZeroTier]。
 */
object RawForwarder {

    @Throws(IOException::class)
    fun forward(
        cfg: ProxyConfig,
        head: RequestHead,
        target: URL,
        body: BodySource,
        responder: ClientResponder,
        cors: List<Header>,
        stats: ProxyStats,
    ): Boolean {
        val scheme = target.protocol.lowercase()
        val host = target.host
        if (host.isNullOrEmpty()) throw PreResponseFailure("target host is empty")
        val port = if (target.port > 0) target.port else if (scheme == "https") 443 else 80

        // ---------- 阶段 0：判断是否走 ZeroTier 出站 ----------
        val forceTransport = head.header("x-proxy-transport")
        val viaZeroTier = ZeroTierRuntime.shouldRouteViaZeroTier(host, forceTransport)

        // ---------- 阶段 1：建连 + 发请求 + 读响应头（任何失败都可降级 fetch）----------
        var conn: UpstreamConn? = null
        var status: Int
        var reason: String
        var upHeaders: List<Header>
        val upReader: BufReader

        try {
            conn = if (viaZeroTier) {
                openZeroTierUpstream(host, port, scheme, cfg.connectTimeoutMs)
            } else {
                openSystemUpstream(host, port, scheme, cfg.connectTimeoutMs)
            }

            val upOut = conn.output  // 已经是 buffered（见各 open* 里的包装）
            upReader = BufReader(conn.input)

            val sent = sendRequest(upOut, cfg, head, target, body)
            stats.addUp(sent)

            conn.setReadTimeout(cfg.connectTimeoutMs + 30_000)
            val parsed = readResponseHead(upReader)
            status = parsed.status
            reason = parsed.reason
            upHeaders = parsed.headers
        } catch (t: Throwable) {
            conn?.close()
            throw PreResponseFailure(
                "connect/forward $host:$port failed: ${t.message}" +
                    if (viaZeroTier) " (zerotier)" else "", t
            )
        }

        // ---------- 阶段 2：写响应（此后失败只能切连接，不能再降级）----------
        try {
            val (upFraming, rawCl, _) = Relay.upstreamFraming(upHeaders, head.method, status)
            val downFraming = Relay.downstreamFraming(upFraming)
            val closeClient = !head.keepAliveHint

            responder.writeHead(
                status = status,
                reason = reason,
                headers = ProxyRules.filterResponseHeaders(upHeaders),
                framing = downFraming,
                contentLength = rawCl,
                extra = cors,
                close = closeClient,
            )

            if (upFraming != Framing.NONE) {
                conn!!.setReadTimeout(cfg.idleTimeoutMs)
                Relay.pump(
                    src = upReader,
                    dst = responder.out(),
                    upFraming = upFraming,
                    upLen = rawCl,
                    downFraming = downFraming,
                    flushEach = true,
                ) { stats.addDown(it) }
            }

            return !closeClient
        } finally {
            conn?.close()
        }
    }

    // -----------------------------------------------------------------------
    // 建连：系统 socket 路径
    // -----------------------------------------------------------------------

    private fun openSystemUpstream(
        host: String,
        port: Int,
        scheme: String,
        connectTimeoutMs: Int,
    ): UpstreamConn {
        var sock: Socket = Socket()
        sock.tcpNoDelay = true
        sock.soTimeout = connectTimeoutMs
        sock.connect(InetSocketAddress(host, port), connectTimeoutMs)

        if (scheme == "https") {
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val tls = factory.createSocket(sock, host, port, true) as SSLSocket
            tls.soTimeout = connectTimeoutMs
            runCatching {
                val p = tls.sslParameters
                p.protocols = arrayOf("TLSv1.3", "TLSv1.2")
                p.endpointIdentificationAlgorithm = "HTTPS"
                tls.sslParameters = p
            }
            tls.startHandshake()
            sock = tls
        }

        val out = BufferedOutputStream(sock.getOutputStream(), 16 * 1024)
        return UpstreamConn(
            input = sock.getInputStream(),
            output = out,
            closer = sock,
            timeoutSetter = { ms -> runCatching { sock.soTimeout = ms } },
            halfCloser = { runCatching { sock.shutdownOutput() } },
            transportLabel = "socket",
        )
    }

    // -----------------------------------------------------------------------
    // 建连：ZeroTier 出站路径
    // -----------------------------------------------------------------------

    private fun openZeroTierUpstream(
        host: String,
        port: Int,
        scheme: String,
        connectTimeoutMs: Int,
    ): UpstreamConn {
        val zt = ZeroTierRuntime.openOutbound(host, port, connectTimeoutMs)

        if (scheme == "https") {
            val tls = ZtTlsSocket(zt, host, port)
            return UpstreamConn(
                input = tls.inputStream,
                output = tls.outputStream,
                closer = Closeable { tls.close() },
                // ZeroTier 侧不支持 SO_RCVTIMEO（理由见 ZtOutboundSocket 类注释）
                timeoutSetter = null,
                halfCloser = null,
                transportLabel = "zerotier+tls",
            )
        }

        return UpstreamConn(
            input = zt.inputStream,
            output = zt.outputStream,
            closer = Closeable { zt.close() },
            timeoutSetter = null,
            halfCloser = { zt.shutdownOutput() },
            transportLabel = "zerotier",
        )
    }

    /** 组装并发送请求行 + 头块 + body，返回 body 的载荷字节数。 */
    @Throws(IOException::class)
    private fun sendRequest(
        upOut: OutputStream,
        cfg: ProxyConfig,
        head: RequestHead,
        target: URL,
        body: BodySource,
    ): Long {
        val path = buildString {
            val p = target.path
            append(if (p.isNullOrEmpty()) "/" else p)
            val q = target.query
            if (!q.isNullOrEmpty()) append('?').append(q)
        }

        val upUA = head.header("x-upstream-user-agent").orEmpty()
        val hdrs = ProxyRules.forwardRequestHeaders(head.headers, head.header("x-upstream-auth"), upUA)
        hdrs.add(0, Header("Host", target.authority ?: target.host))

        // UA 覆盖仅在宿主没给 X-Upstream-User-Agent 时生效：承载头代表上游真实 UA（opencode 门禁依赖）。
        if (cfg.userAgentOverride.isNotEmpty() && upUA.isEmpty()) {
            hdrs.removeAll { it.name.equals("user-agent", ignoreCase = true) }
            hdrs.add(Header("User-Agent", cfg.userAgentOverride))
        }

        val cl = body.contentLength
        val reqFraming = when {
            cl == null -> Framing.CHUNKED
            cl > 0L -> Framing.LENGTH
            BodyReader.declaresBody(head) -> Framing.LENGTH
            else -> Framing.NONE
        }
        when (reqFraming) {
            Framing.LENGTH -> hdrs.add(Header("Content-Length", (cl ?: 0L).toString()))
            Framing.CHUNKED -> hdrs.add(Header("Transfer-Encoding", "chunked"))
            else -> Unit
        }
        // 不做上游连接复用：一跳一连接，语义最简单也最不容易出分帧错位。
        hdrs.add(Header("Connection", "close"))

        val sb = StringBuilder(512)
        sb.append(head.method).append(' ').append(path).append(" HTTP/1.1").append(HttpHead.CRLF)
        for (h in hdrs) {
            sb.append(h.name).append(": ").append(h.value).append(HttpHead.CRLF)
        }
        sb.append(HttpHead.CRLF)
        upOut.write(sb.toString().toByteArray(Charsets.ISO_8859_1))

        if (reqFraming == Framing.NONE) {
            upOut.flush()
            return 0L
        }
        val framed: OutputStream =
            if (reqFraming == Framing.CHUNKED) ChunkedOutputStream(upOut) else upOut
        val n = body.copyPayloadTo(framed)
        if (framed is ChunkedOutputStream) framed.finish()
        upOut.flush()
        return n
    }

    private data class ParsedResponse(val status: Int, val reason: String, val headers: List<Header>)

    /** 读状态行 + 头块，自动跳过 1xx 中间响应（100/103 等）。 */
    @Throws(IOException::class)
    private fun readResponseHead(reader: BufReader): ParsedResponse {
        var round = 0
        while (true) {
            val line = reader.readLine() ?: throw IOException("upstream closed before response")
            if (line.isEmpty()) continue
            val sp = line.indexOf(' ')
            if (sp <= 0) throw IOException("bad status line: ${line.take(80)}")
            val rest = line.substring(sp + 1).trim()
            val code = rest.substringBefore(' ').toIntOrNull()
                ?: throw IOException("bad status code: ${line.take(80)}")
            val reason = if (rest.length > 4) rest.substring(4).trim() else ""

            val headers = ArrayList<Header>(24)
            while (true) {
                val h = reader.readLine() ?: throw IOException("EOF inside upstream headers")
                if (h.isEmpty()) break
                if (h[0] == ' ' || h[0] == '\t') continue
                val i = h.indexOf(':')
                if (i <= 0) continue
                headers.add(Header(h.substring(0, i).trim(), h.substring(i + 1).trim()))
            }

            if (code in 100..199 && code != 101) {
                if (++round > 4) throw IOException("too many informational responses")
                continue
            }
            return ParsedResponse(code, reason, headers)
        }
    }
}
