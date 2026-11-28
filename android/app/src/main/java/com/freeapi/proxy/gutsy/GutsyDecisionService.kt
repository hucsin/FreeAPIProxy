package com.freeapi.proxy.gutsy

import android.util.Log
import com.freeapi.proxy.core.BufReader
import com.freeapi.proxy.core.InboundConn
import com.freeapi.proxy.core.InboundListener
import com.freeapi.proxy.core.ProxyLog
import com.freeapi.proxy.core.SysListener
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.BufferedOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * gutsy 决策模型 HTTP 服务
 *
 * 监听 7543 端口，提供 /v1/systemone 接口，格式与 jev system_one 逐字同构。
 *
 * 支持多种入口：
 * 1. 系统 socket（0.0.0.0:7543）— 局域网/本机访问
 * 2. ZeroTier 虚拟网络（libzt） — 同 ZeroTier 网络的设备访问
 *
 * 监听器可以动态添加/移除（用于 ZeroTier 网络就绪后挂载）。
 *
 * 并发模型：
 * - 每个入口一个 accept 线程
 * - 请求交给线程池处理（核心 2，最大 8，排队 16）
 * - llama.cpp 推理本身由 GutsyInferenceEngine 的 Mutex 串行化
 * - 连接空闲超时由空闲回收线程管理
 */
class GutsyDecisionService(
    private val port: Int = GUTSY_SERVICE_PORT,
    /**
     * API Key 校验函数：(authHeader: String?) -> Boolean
     * 返回 true 表示通过，返回 false 表示拒绝（401）。
     * 为 null 时不校验。
     */
    private val apiKeyValidator: ((String?) -> Boolean)? = null,
    /**
     * 应用内日志（同时镜像到 logcat）。为 null 时只写 logcat。
     *
     * 为什么要接这个：以前决策服务的请求链路只写 logcat，用户手机上
     * 看不到任何东西，出问题时（客户端 0 字节超时、没有任何响应）分不清是
     * 「连接没被 accept」「鉴权挂了」还是「推理卡住」——只能靠猜。
     */
    private val logger: ProxyLog? = null
) {

    companion object {
        private const val TAG = "GutsyDecisionSvc"
        private const val OUT_BUF = 16 * 1024
        private const val IDLE_TIMEOUT_MS = 60_000L
        private const val REAP_INTERVAL_MS = 15_000L
        private const val MAX_CONNECTIONS = 32

        /** 请求体上限（字节）。超过直接 413，避免 OOM */
        private const val MAX_BODY_BYTES = 1_048_576

        /** 读取请求行/头/体的超时（只对系统 socket 生效；ZeroTier 侧忽略） */
        private const val REQUEST_READ_TIMEOUT_MS = 20_000

        /**
         * 单次推理的看门狗超时。
         *
         * llama.cpp 的 native 调用**无法被中断**，所以这里不是"掐死推理"，
         * 而是"到点先给客户端一个 504"，避免请求永远挂在那里（客户端只看到
         * 0 字节超时，完全无法判断服务端到底怎么了）。
         */
        private const val INFERENCE_TIMEOUT_MS = 90_000L

        /** accept 连续失败多少次后放弃该入口（交给监督线程重挂） */
        private const val MAX_ACCEPT_ERRORS = 3
    }

    private val gson = Gson()
    private val listeners = ArrayList<InboundListener>()
    /** 每个入口的 accept 线程（label -> Thread），用于健康检查 */
    private val acceptThreads = LinkedHashMap<String, Thread>()
    private val live = ConcurrentHashMap.newKeySet<GutsyConnection>()

    @Volatile
    private var startedAtMs: Long = 0L

    @Volatile
    private var running = false

    @Volatile
    private var reaper: Thread? = null

    private val requestCount = AtomicInteger(0)
    private val errorCount = AtomicInteger(0)

    /** 连接处理线程池 */
    private var connPool: ThreadPoolExecutor? = null

    // ---- 统计 ----

    data class Stats(
        val running: Boolean,
        val activeConnections: Int,
        val totalRequests: Long,
        val totalErrors: Long,
        val pendingInference: Int,
        val queuedConnections: Int
    )

    fun getStats(): Stats = Stats(
        running = running,
        activeConnections = live.size,
        totalRequests = requestCount.get().toLong(),
        totalErrors = errorCount.get().toLong(),
        pendingInference = GutsyInferenceEngine.pendingRequests(),
        queuedConnections = connPool?.queue?.size ?: 0
    )

    /** 当前活跃的监听器标签列表 */
    @Synchronized
    fun activeListeners(): List<String> = listeners.map { it.label }

    /**
     * 每个入口的 accept 循环是否还活着。
     *
     * 这是本次最关键的诊断信息：只要某个入口的 accept 线程死了，
     * 内核/lwIP 依然会完成 TCP 三次握手（连接**看起来**是通的），
     * 但再也没有人 accept → 客户端上传完数据后就永远等不到任何字节。
     */
    @Synchronized
    fun acceptHealth(): Map<String, Boolean> =
        acceptThreads.mapValues { (_, t) -> t.isAlive }

    /** 供 /health 展示的入口状态（accepting / stopped） */
    @Synchronized
    fun entryStatus(): Map<String, String> =
        acceptThreads.mapValues { (_, t) -> if (t.isAlive) "accepting" else "stopped" }

    // ---- 启动/停止 ----

    @Synchronized
    fun start(): String? {
        if (running) return null

        // 连接线程池：I/O 密集型（读请求 + 等推理 + 写响应）
        connPool = ThreadPoolExecutor(
            2, 8, 60L, TimeUnit.SECONDS,
            LinkedBlockingQueue(16),
            { r -> Thread(r, "gutsy-conn").apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy()
        )

        // 系统 socket 监听器（主入口，必须成功）
        val sysListener = try {
            SysListener(port)
        } catch (t: Throwable) {
            val msg = "决策服务监听 $port 失败：${t.message ?: t.javaClass.simpleName}"
            Log.e(TAG, msg)
            connPool?.shutdown()
            connPool = null
            return msg
        }

        running = true
        startedAtMs = System.currentTimeMillis()
        requestCount.set(0)
        errorCount.set(0)

        attach(sysListener)

        // 启动空闲回收线程
        reaper = Thread({ reapLoop() }, "gutsy-reaper").apply {
            isDaemon = true
            start()
        }

        Log.i(TAG, "决策服务已启动 · 端口 $port · 入口 ${activeListeners().joinToString("+")}")
        return null
    }

    /**
     * 重建系统 socket 入口（accept 线程意外死亡时由监督线程调用）。
     *
     * 之所以需要：旧监听器的 accept 线程一旦退出，端口在系统里仍然是 listen 状态，
     * 连接能连上却永远不会被接受，属于"看起来正常、实际上哑了"的最坏情况。
     */
    @Synchronized
    fun rebindSocket(): Boolean {
        if (!running) return false
        val old = listeners.firstOrNull { it.label == SysListener.LABEL }
        if (old != null) {
            listeners.remove(old)
            acceptThreads.remove(old.label)
            runCatching { old.close() }
        }
        return try {
            attach(SysListener(port))
            logger?.info("决策服务系统入口已重建 · 端口 $port")
            true
        } catch (t: Throwable) {
            logger?.error("决策服务系统入口重建失败：${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false

        for (l in listeners) {
            runCatching { l.close() }
        }
        listeners.clear()
        acceptThreads.clear()

        reaper?.interrupt()
        reaper = null

        for (c in live) {
            runCatching { c.close() }
        }
        live.clear()

        connPool?.shutdownNow()
        connPool = null

        Log.i(TAG, "决策服务已停止")
    }

    // ---- 动态监听器管理 ----

    /**
     * 动态添加监听器（例如 ZeroTier 网络就绪后挂载）
     * @return 是否添加成功；标签已存在时返回 true（幂等）
     */
    @Synchronized
    fun addListener(listener: InboundListener): Boolean {
        if (!running) return false
        if (listeners.any { it.label == listener.label }) return true
        attach(listener)
        Log.i(TAG, "已挂载监听入口：${listener.label}")
        return true
    }

    /**
     * 动态移除监听器
     * @return 是否找到了并移除
     */
    @Synchronized
    fun removeListener(label: String): Boolean {
        val target = listeners.firstOrNull { it.label == label } ?: return false
        listeners.remove(target)
        runCatching { target.close() }
        // accept 线程会因为 listener.close() 而从 accept 中抛出异常并退出
        Log.i(TAG, "已摘除监听入口：$label")
        return true
    }

    private fun attach(listener: InboundListener) {
        listeners.add(listener)
        val t = Thread({ acceptLoop(listener) }, "gutsy-accept-${listener.label}").apply {
            isDaemon = true
            start()
        }
        acceptThreads[listener.label] = t
    }

    private fun acceptLoop(listener: InboundListener) {
        var errors = 0
        while (running) {
            val conn = try {
                listener.accept()
            } catch (t: Throwable) {
                if (!running) break
                errors++
                val msg = "accept 异常(${listener.label}) 第 $errors 次：" +
                    "${t.javaClass.simpleName}: ${t.message}"
                Log.e(TAG, msg)
                logger?.warn("决策服务 $msg")
                if (errors >= MAX_ACCEPT_ERRORS) {
                    logger?.error(
                        "决策服务入口 ${listener.label} 连续 $errors 次 accept 失败，" +
                            "已停止接收新连接（监督线程会尝试重挂）"
                    )
                    return
                }
                // 退避后重试：单次 EINTR/瞬时错误不该让整个入口永久变哑
                runCatching { Thread.sleep(200L * errors) }
                continue
            } ?: break

            errors = 0

            // 过载保护：连接数太多就拒绝
            if (live.size >= MAX_CONNECTIONS) {
                runCatching {
                    val out = BufferedOutputStream(conn.output, OUT_BUF)
                    sendError(out, 503, "Too many connections")
                    out.flush()
                }
                runCatching { conn.close() }
                continue
            }

            val gConn = GutsyConnection(conn)
            live.add(gConn)

            val pool = connPool
            if (pool == null) {
                gConn.close()
                live.remove(gConn)
                continue
            }

            try {
                pool.execute { serve(gConn) }
            } catch (_: Throwable) {
                // 队列已满
                runCatching {
                    val out = BufferedOutputStream(gConn.output, OUT_BUF)
                    sendError(out, 503, "Service busy")
                    out.flush()
                }
                gConn.close()
                live.remove(gConn)
            }
        }
    }

    // ---- 请求处理 ----

    private fun serve(conn: GutsyConnection) {
        val entry = conn.entry
        val remote = conn.remote
        val startedAt = System.currentTimeMillis()
        try {
            // 只对系统 socket 生效：避免半开连接永久占住线程池里的线程
            conn.setReadTimeout(REQUEST_READ_TIMEOUT_MS)

            val reader = BufReader(conn.input, 8 * 1024)
            val out = BufferedOutputStream(conn.output, OUT_BUF)

            // 决策服务是短连接模型，一个请求后关闭
            // 读取请求行
            val requestLine = try {
                reader.readLine()
            } catch (_: Throwable) {
                return
            } ?: return

            conn.touch()

            // 解析请求行：METHOD PATH HTTP/1.1
            val parts = requestLine.split(' ', limit = 3)
            if (parts.size < 3) {
                logger?.warn("决策请求格式错误（$entry $remote）：$requestLine")
                sendError(out, 400, "Bad Request")
                return
            }

            val method = parts[0].uppercase()
            // path 允许带 query（如 /v1/systemone?x=1），路由只看路径部分
            val path = parts[1].substringBefore('?').substringBefore('#')

            // 读取 headers
            val headers = HashMap<String, String>()
            var contentLength = 0
            while (true) {
                val line = reader.readLine() ?: break
                conn.touch()
                if (line.isEmpty()) break
                val colonIdx = line.indexOf(':')
                if (colonIdx > 0) {
                    val name = line.substring(0, colonIdx).trim().lowercase()
                    val value = line.substring(colonIdx + 1).trim()
                    headers[name] = value
                    if (name == "content-length") {
                        // 非法值记 -1，后面直接 400，避免被当成空 body 继续推理
                        contentLength = value.toIntOrNull() ?: -1
                    }
                }
            }

            if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) {
                // 本服务只解析 Content-Length 定长的请求体；chunked 会读不到长度，
                // 明确拒绝比"看起来收了但 body 为空"更容易排查
                logger?.warn("决策请求使用 chunked 编码（$entry $remote），不受支持")
                sendError(out, 411, "Chunked transfer-encoding is not supported; send Content-Length")
                return
            }

            // 读取 body（按**字节**，与 Content-Length 语义一致；限制大小，防止 OOM）
            val bodyBytes = when {
                contentLength < 0 -> {
                    sendError(out, 400, "Invalid Content-Length")
                    return
                }
                contentLength > MAX_BODY_BYTES -> {
                    sendError(out, 413, "Payload Too Large")
                    return
                }
                contentLength == 0 -> ByteArray(0)
                else -> {
                    val buf = ByteArray(contentLength)
                    var totalRead = 0
                    while (totalRead < contentLength) {
                        val n = reader.readSome(buf, totalRead, contentLength - totalRead)
                        if (n < 0) break
                        totalRead += n
                        conn.touch()
                    }
                    if (totalRead < contentLength) {
                        // 短读 = 对端提前关闭或读超时；不能再继续，否则会拿半个 JSON 去推理
                        logger?.warn(
                            "决策请求 body 不完整（$entry $remote）：$totalRead/$contentLength 字节"
                        )
                        sendError(out, 400, "Incomplete request body ($totalRead/$contentLength bytes)")
                        return
                    }
                    buf
                }
            }
            val body = String(bodyBytes, Charsets.UTF_8)

            requestCount.incrementAndGet()
            logger?.traffic("决策请求 ← $entry $remote  $method $path  ${bodyBytes.size}B")

            // 同步处理请求（推理引擎内部有 Mutex 串行化）
            try {
                handleRequestSync(method, path, body, headers, out)
            } catch (t: Throwable) {
                Log.e(TAG, "请求处理失败: ${t.message}", t)
                errorCount.incrementAndGet()
                logger?.error("决策请求失败（$path）：${t.javaClass.simpleName}: ${t.message}")
                runCatching { sendError(out, 500, "Internal Server Error: ${t.message}") }
            }

            val elapsed = System.currentTimeMillis() - startedAt
            if (elapsed > 5_000L) {
                logger?.warn("决策请求耗时 ${elapsed}ms（$entry $remote $method $path）")
            }
        } catch (t: Throwable) {
            if (running) {
                Log.w(TAG, "连接异常: ${t.javaClass.simpleName}: ${t.message}")
                logger?.warn("决策连接异常（$entry $remote）：${t.javaClass.simpleName}: ${t.message}")
            }
        } finally {
            conn.close()
            live.remove(conn)
        }
    }

    private fun handleRequestSync(
        method: String,
        path: String,
        body: String,
        headers: Map<String, String>,
        out: BufferedOutputStream
    ) {
        // CORS 预检
        if (method == "OPTIONS") {
            sendCorsPreflight(out, headers["origin"])
            return
        }

        // 路由
        when {
            path == "/health" || path == "/v1/health" -> {
                // 把入口健康度也吐出来：客户端连得上但永远没响应时，
                // 一眼就能在这里看到是不是 accept 循环死了。
                sendJson(out, 200, mapOf(
                    "status" to "ok",
                    "model" to GutsyInferenceEngine.currentModelName,
                    "ready" to GutsyInferenceEngine.isReady,
                    "pending" to GutsyInferenceEngine.pendingRequests(),
                    "queue" to (connPool?.queue?.size ?: 0),
                    "connections" to live.size,
                    "requests" to requestCount.get(),
                    "errors" to errorCount.get(),
                    "uptime_ms" to if (startedAtMs > 0)
                        System.currentTimeMillis() - startedAtMs else 0,
                    "entries" to entryStatus()
                ))
            }

            path == "/v1/models" || path == "/v1/models/list" -> {
                val models = if (GutsyInferenceEngine.isReady) {
                    listOf(mapOf("id" to GutsyInferenceEngine.currentModelName, "object" to "model"))
                } else {
                    emptyList()
                }
                sendJson(out, 200, mapOf("object" to "list", "data" to models))
            }

            // 诊断端点：FastRPC/Hexagon NPU 探针（不影响推理）
            path == "/v1/hexagon" || path == "/hexagon" -> {
                val probe = runCatching { GutsyInferenceEngine.probeFastrpc() }
                    .getOrElse {
                        "{\"error\":\"${it.javaClass.simpleName}: ${it.message}\"}"
                    }
                sendJsonRaw(out, 200, probe)
            }

            path == "/v1/maps" || path == "/maps" -> {
                val r = runCatching { GutsyInferenceEngine.dumpSoMaps() }
                    .getOrElse { "{\"error\":\"${it.message}\"}" }
                sendJsonRaw(out, 200, r)
            }

            path == "/v1/systemone" || path == "/api/v1/systemone" -> {
                if (method != "POST") {
                    sendError(out, 405, "Method Not Allowed")
                    return
                }
                // API Key 鉴权
                val validator = apiKeyValidator
                if (validator != null) {
                    val authHeader = headers["authorization"] ?: headers["Authorization"]
                    if (!validator(authHeader)) {
                        logger?.warn(
                            "决策请求被拒绝（401）：API Key 不匹配 / 未开启校验规则" +
                                " · Authorization=${if (authHeader.isNullOrBlank()) "(缺失)" else "(已提供)"}" +
                                " · X-API-Key=${if (headers["x-api-key"].isNullOrBlank()) "(缺失)" else "(已提供)"}"
                        )
                        sendError(out, 401, "Invalid or missing API key")
                        return
                    }
                }
                handleSystemOne(body, out)
            }

            else -> {
                sendError(out, 404, "Not Found: $path")
            }
        }
    }

    private fun handleSystemOne(body: String, out: BufferedOutputStream) {
        if (!GutsyInferenceEngine.isReady) {
            sendError(out, 503, "Model not loaded. Please download and load a model first.")
            return
        }

        if (body.isEmpty()) {
            sendError(out, 400, "Empty request body")
            return
        }

        try {
            // 解析请求
            val requestMap = gson.fromJson(body, Map::class.java) as Map<*, *>
            val state = requestMap["state"] ?: throw IllegalArgumentException("Missing 'state' field")
            val questions = requestMap["questions"] as? Map<*, *>
                ?: throw IllegalArgumentException("Missing or invalid 'questions' field")

            // 转换 questions 格式
            @Suppress("UNCHECKED_CAST")
            val questionsTyped = questions as Map<String, Map<String, Any>>

            // 执行推理（阻塞，由调用方线程池调度；推理引擎内部 Mutex 串行化）
            val inferStart = System.currentTimeMillis()
            logger?.info(
                "决策推理开始 · state ${state.toString().length} 字符 · " +
                    "${questionsTyped.size} 题 · 排队 ${GutsyInferenceEngine.pendingRequests()}"
            )
            val result = runBlockingInference(INFERENCE_TIMEOUT_MS) {
                GutsyInferenceEngine.systemOne(state, questionsTyped)
            }
            logger?.info("决策推理完成 · ${System.currentTimeMillis() - inferStart}ms")

            // 返回结果
            val resultJson = gson.toJson(result)
            sendJsonRaw(out, 200, resultJson)

        } catch (e: InferenceTimeoutException) {
            Log.w(TAG, "systemOne 超时: ${e.message}")
            errorCount.incrementAndGet()
            logger?.error("决策推理超时：${e.message}（模型可能过大或设备太慢，可先试 Q4_K_M）")
            sendError(out, 504, "Inference timeout: ${e.message}")
        } catch (e: IllegalArgumentException) {
            logger?.warn("决策请求参数错误：${e.message}")
            sendError(out, 400, e.message ?: "Bad Request")
        } catch (e: RuntimeException) {
            Log.w(TAG, "systemOne 失败: ${e.message}")
            errorCount.incrementAndGet()
            logger?.warn("决策推理失败：${e.message}")
            sendError(out, 503, e.message ?: "Inference failed")
        } catch (t: Throwable) {
            Log.e(TAG, "systemOne 异常: ${t.message}", t)
            errorCount.incrementAndGet()
            logger?.error("决策推理异常：${t.javaClass.simpleName}: ${t.message}")
            sendError(out, 500, "Internal Error: ${t.message}")
        }
    }

    /** 推理看门狗超时（native 不可中断，仅用于尽快给客户端一个明确答复） */
    private class InferenceTimeoutException(message: String) : RuntimeException(message)

    /**
     * 在当前线程阻塞执行推理（因为 GutsyInferenceEngine.systemOne 是 suspend 函数，
     * 这里用 runBlocking 桥接）。
     *
     * @param timeoutMs 看门狗超时。超时后抛 [InferenceTimeoutException]，
     *   但 native 推理线程仍会继续跑完（无法中断），后续请求会继续排在 Mutex 后面。
     */
    private fun <T> runBlockingInference(timeoutMs: Long, block: suspend () -> T): T {
        var result: T? = null
        var error: Throwable? = null
        val lock = CountDownLatch(1)

        CoroutineScope(Dispatchers.Default).launch {
            try {
                result = block()
            } catch (t: Throwable) {
                error = t
            } finally {
                lock.countDown()
            }
        }

        if (!lock.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            throw InferenceTimeoutException("超过 ${timeoutMs / 1000}s 仍未返回")
        }
        val e = error
        if (e != null) throw e
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    // ---- 响应工具 ----

    private fun sendJson(out: BufferedOutputStream, status: Int, data: Any) {
        val json = gson.toJson(data)
        sendJsonRaw(out, status, json)
    }

    private fun sendJsonRaw(out: BufferedOutputStream, status: Int, json: String) {
        val bodyBytes = json.toByteArray(Charsets.UTF_8)
        val statusText = when (status) {
            200 -> "OK"
            204 -> "No Content"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            411 -> "Length Required"
            413 -> "Payload Too Large"
            500 -> "Internal Server Error"
            503 -> "Service Unavailable"
            504 -> "Gateway Timeout"
            else -> "Unknown"
        }

        val header = "HTTP/1.1 $status $statusText\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
            "Access-Control-Allow-Headers: Content-Type, Authorization\r\n" +
            "Connection: close\r\n" +
            "\r\n"

        out.write(header.toByteArray(Charsets.ISO_8859_1))
        out.write(bodyBytes)
        out.flush()
    }

    private fun sendError(out: BufferedOutputStream, status: Int, message: String) {
        val errorBody = mapOf(
            "error" to mapOf(
                "message" to message,
                "code" to status
            )
        )
        sendJson(out, status, errorBody)
    }

    private fun sendCorsPreflight(out: BufferedOutputStream, origin: String?) {
        val header = "HTTP/1.1 204 No Content\r\n" +
            "Access-Control-Allow-Origin: ${origin ?: "*"}\r\n" +
            "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
            "Access-Control-Allow-Headers: Content-Type, Authorization\r\n" +
            "Access-Control-Max-Age: 86400\r\n" +
            "Content-Length: 0\r\n" +
            "\r\n"
        out.write(header.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    // ---- 空闲回收 ----

    private fun reapLoop() {
        while (running) {
            try {
                Thread.sleep(REAP_INTERVAL_MS)
            } catch (_: InterruptedException) {
                return
            }
            if (!running) return

            val now = System.currentTimeMillis()
            val toRemove = ArrayList<GutsyConnection>()
            for (c in live) {
                if (now - c.lastActivityMs > IDLE_TIMEOUT_MS) {
                    toRemove.add(c)
                }
            }
            for (c in toRemove) {
                runCatching { c.close() }
                live.remove(c)
            }
        }
    }

    // ---- 连接包装 ----

    private class GutsyConnection(
        private val conn: InboundConn
    ) {
        val input get() = conn.input
        val output get() = conn.output

        /** 日志用：入口标签（socket / zerotier）与来源地址 */
        val entry: String get() = conn.source.name.lowercase()
        val remote: String get() = conn.remoteLabel

        fun setReadTimeout(ms: Int) = conn.setReadTimeout(ms)

        @Volatile
        var lastActivityMs: Long = System.currentTimeMillis()
            private set

        fun touch() {
            lastActivityMs = System.currentTimeMillis()
        }

        fun close() {
            runCatching { conn.close() }
        }
    }
}
