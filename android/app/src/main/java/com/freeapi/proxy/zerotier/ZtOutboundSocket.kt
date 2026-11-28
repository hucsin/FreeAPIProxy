package com.freeapi.proxy.zerotier

import com.zerotier.sockets.ZeroTierNative
import com.zerotier.sockets.ZeroTierSocket
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress

/**
 * ZeroTier 出站 TCP 连接。
 *
 * 为什么需要这个封装——直接用 [ZeroTierSocket] 有几个坑：
 *
 * 1. **`setSoTimeout` 有毒**：`ZeroTierInputStream.read()` 把 EINTR(-104)
 *    和 EOF 一起返回 -1，设了读超时会把空闲误判成对端断开。
 *    所以这里把读超时做成 no-op，超时由上层（业务侧）用空闲计时兜底。
 * 2. **单字节 `read()` 有符号问题**：必须走 `read(byte[],int,int)`。
 *    用 [com.freeapi.proxy.core.BufReader] 包装天然安全。
 * 3. **它不是 `java.net.Socket`**：不能直接传给 `SSLSocketFactory`。
 *    HTTPS 场景需要用 [ZtTlsSocket] 在上面架一层 SSLEngine。
 *
 * ## 与入站 [ZtListener] 产出的 [com.freeapi.proxy.core.InboundConn] 的关系
 *
 * 两者都是「包一层 ZeroTierSocket 暴露标准流」，但方向相反：
 * - InboundConn 是入站侧的连接抽象，屏蔽系统 socket 与 ZT socket 的差异
 * - 本类是出站侧的 ZT 连接，只在「确定走 ZT 出站」时由 RawForwarder / Tunnel 使用
 */
class ZtOutboundSocket(
    host: String,
    port: Int,
    connectTimeoutMs: Int,
) {
    private val ztSocket: ZeroTierSocket

    val inputStream: InputStream
    val outputStream: OutputStream

    init {
        val addr = InetAddress.getByName(host)
        val family = if (addr is java.net.Inet6Address)
            ZeroTierNative.ZTS_AF_INET6 else ZeroTierNative.ZTS_AF_INET

        val s = ZeroTierSocket(family, ZeroTierNative.ZTS_SOCK_STREAM, 0)
        try {
            runCatching { s.setTcpNoDelayEnabled(true) }
            // ⚠️ 注意：libzt 的 zts_connect 是阻塞的，没有非阻塞 + select 的
            // Java 绑定。connectTimeoutMs 在这里只是参数对齐，实际超时由
            // ZeroTier 协议栈自身的连接超时控制（通常 30s 左右）。
            s.connect(addr, port)
        } catch (t: Throwable) {
            runCatching { s.close() }
            throw IOException("ZeroTier 连接 $host:$port 失败：${t.message}", t)
        }
        ztSocket = s

        inputStream = ztSocket.getInputStream()
        outputStream = BufferedOutputStream(ztSocket.getOutputStream(), OUT_BUF)
    }

    /**
     * 设读超时——对 ZeroTier 来说这是 no-op。
     *
     * 原因见类注释第 1 条：`ZeroTierInputStream.read()` 把 SO_RCVTIMEO 产生的
     * EINTR 当成 EOF 返回，会破坏上层的 keep-alive / SSE 逻辑。
     * 上层如果需要超时控制，必须自己用「最后活动时间 + 监控线程」的方式做。
     */
    fun setReadTimeout(@Suppress("UNUSED_PARAMETER") ms: Int) {
        // no-op
    }

    fun shutdownOutput() {
        runCatching { ztSocket.shutdownOutput() }
    }

    fun close() {
        runCatching { outputStream.flush() }
        runCatching { ztSocket.close() }
    }

    val remoteLabel: String
        get() = runCatching {
            "zt:${ztSocket.getRemoteAddress()?.hostAddress}:${ztSocket.getRemotePort()}"
        }.getOrDefault("zt:?")

    companion object {
        private const val OUT_BUF = 16 * 1024
    }
}
