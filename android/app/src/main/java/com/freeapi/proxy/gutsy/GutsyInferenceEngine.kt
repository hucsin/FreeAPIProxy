package com.freeapi.proxy.gutsy

import android.content.Context
import android.util.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * gutsy 决策推理引擎（单例，带并发控制）
 *
 * 由于 llama.cpp 的上下文是单线程的（一个 context 同一时间只能做一次 decode），
 * 这里用 Mutex 保证同一时间只有一个推理请求在执行。
 * 并发请求排队等待，由线程池调度。
 *
 * 小米15（骁龙8至尊版）优化：
 * - 4线程推理（大核集群）
 * - 温度 1.2（gutsy 默认）
 * - ctx 2048（决策模型够用，省内存）
 */
object GutsyInferenceEngine {

    private const val TAG = "GutsyInference"

    // ---- 并发控制 ----

    /**
     * 推理互斥锁：llama.cpp 单 context 不能并发 decode
     * 所有推理请求必须持有这个锁才能执行
     */
    private val inferenceMutex = Mutex()

    /** 排队请求数（用于统计和过载保护） */
    private val pendingCount = AtomicInteger(0)

    /** 最大排队数：超过就直接返回 503，避免内存溢出 */
    private const val MAX_PENDING = 8

    /** 推理线程池：CPU 密集型，核心数设为 2 足够（实际 decode 由 llama.cpp 内部多线程） */
    private val executor: ThreadPoolExecutor by lazy {
        ThreadPoolExecutor(
            1, 2, 60L, TimeUnit.SECONDS,
            LinkedBlockingQueue(MAX_PENDING),
            { r -> Thread(r, "gutsy-inference").apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy()
        )
    }

    // ---- 模型状态 ----

    @Volatile
    private var native: GutsyNative? = null

    @Volatile
    private var currentModel: GutsyModelVariant? = null

    @Volatile
    var temperature: Float = 1.2f
        private set

    /** 推理引擎是否就绪（模型已加载） */
    val isReady: Boolean
        get() = native?.nativeIsLoaded() == true

    /** 当前加载的模型名 */
    val currentModelName: String
        get() = native?.nativeGetModelName() ?: ""

    // ---- 初始化与加载 ----

    /**
     * 确保原生库已加载（不加载模型）
     */
    fun ensureNative(): Boolean {
        if (native != null) return true
        synchronized(this) {
            if (native != null) return true
            if (!GutsyNative.ensureLoaded()) {
                Log.e(TAG, "Native 库加载失败: ${GutsyNative.getLoadError()}")
                return false
            }
            native = GutsyNative()
            return true
        }
    }

    /**
     * 加载指定模型。如果模型已加载且相同，直接返回 true。
     *
     * @return 是否加载成功
     */
    suspend fun loadModel(context: Context, variant: GutsyModelVariant): Boolean {
        if (!ensureNative()) return false

        // Hexagon：把 assets 里的 DSP skel 释放成真实文件，并告知 native
        // （fastrpc 的 ADSP_LIBRARY_PATH 搜索）。失败不影响 CPU 推理。
        GutsyModelManager.ensureHtpSkel(context)?.let { dir ->
            native?.nativeSetSkelDir(dir.absolutePath)
        }

        val modelFile = GutsyModelManager.getModelFile(context, variant)
        if (!modelFile.exists()) {
            Log.e(TAG, "模型文件不存在: ${modelFile.absolutePath}")
            return false
        }

        // 如果已加载同一模型，直接返回
        if (isReady && currentModel == variant) {
            Log.d(TAG, "模型已加载: ${variant.fileName}")
            return true
        }

        // 切换模型：先释放旧模型
        inferenceMutex.withLock {
            // 双重检查
            if (isReady && currentModel == variant) return true

            val n = native ?: return false

            // 释放旧模型
            if (n.nativeIsLoaded()) {
                n.nativeRelease()
                Log.d(TAG, "已释放旧模型: $currentModelName")
            }

            // 加载新模型
            val startTime = System.currentTimeMillis()
            val success = n.nativeLoadModel(modelFile.absolutePath, 2048)
            val elapsed = System.currentTimeMillis() - startTime

            if (success) {
                n.nativeSetTemperature(temperature)
                currentModel = variant
                Log.i(TAG, "模型加载成功: ${variant.fileName}, 耗时 ${elapsed}ms")
            } else {
                Log.e(TAG, "模型加载失败: ${n.nativeGetLastError()}")
            }

            return success
        }
    }

    /**
     * 释放当前模型
     */
    fun release() {
        native?.nativeRelease()
        currentModel = null
    }

    /**
     * 设置温度
     */
    fun setTemperature(temp: Float) {
        temperature = temp
        native?.nativeSetTemperature(temp)
    }

    // ---- 推理接口 ----

    /**
     * 执行 system_one 决策（异步排队）
     *
     * @param state state（字符串或 Map）
     * @param questions 问题字典
     * @return 决策结果
     * @throws RuntimeException 如果推理失败或队列已满
     */
    suspend fun systemOne(
        state: Any,
        questions: Map<String, Map<String, Any>>
    ): GutsyResult {
        if (!isReady) {
            throw RuntimeException("模型未加载，请先下载并加载模型")
        }

        val pending = pendingCount.incrementAndGet()
        try {
            if (pending > MAX_PENDING) {
                throw RuntimeException("推理队列已满，请稍后重试（当前排队: $pending）")
            }

            val stateJson = stateToJson(state)
            val questionsJson = questionsToJson(questions)

            return inferenceMutex.withLock {
                val n = native ?: throw RuntimeException("引擎未初始化")
                val resultJson = n.nativeSystemOne(stateJson, questionsJson)

                // 检查是否是错误响应
                if (resultJson.contains("\"error\"")) {
                    throw RuntimeException("推理失败: $resultJson")
                }

                parseGutsyResult(resultJson)
            }
        } finally {
            pendingCount.decrementAndGet()
        }
    }

    /** 当前排队中的请求数 */
    fun pendingRequests(): Int = pendingCount.get()

    /**
     * FastRPC/Hexagon NPU 探针（见 GutsyNative.nativeProbeFastrpc）。
     * 仅做诊断，不影响推理；native 未加载时返回错误 JSON。
     */
    fun probeFastrpc(): String {
        if (!ensureNative()) return "{\"error\":\"native not loaded\"}"
        return native?.nativeProbeFastrpc() ?: "{\"error\":\"native null\"}"
    }

    fun dumpSoMaps(): String {
        if (!ensureNative()) return "{\"error\":\"native not loaded\"}"
        return native?.nativeDumpSoMaps() ?: "{\"error\":\"native null\"}"
    }
}
