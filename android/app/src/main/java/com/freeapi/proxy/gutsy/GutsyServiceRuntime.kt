package com.freeapi.proxy.gutsy

import android.content.Context
import android.util.Log
import com.freeapi.proxy.RunState
import com.freeapi.proxy.core.ProxyLog
import com.freeapi.proxy.zerotier.ZeroTierRuntime
import com.freeapi.proxy.zerotier.ZtListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * gutsy 决策服务运行时（进程内单例）
 *
 * 职责：
 * 1. 决策服务（GutsyDecisionService）的生命周期管理
 * 2. 与 ZeroTier 运行时的集成：ZT 网络就绪后挂上 7543 端口的 ZT 监听器
 * 3. 模型加载/切换的协调
 * 4. 默认加入指定 ZeroTier 网络（cf719fd5405537b3）
 *
 * 设计对齐 ProxyRuntime / ZeroTierRuntime：UI 直接读进程内单例，不引入 Binder/IPC。
 */
object GutsyServiceRuntime {

    private const val TAG = "GutsySvcRuntime"

    /** 日志（由 ProxyRuntime 注入） */
    @Volatile
    var log: ProxyLog? = null

    /** 应用上下文（在 start 时保存，用于 API Key 校验等需要 Context 的地方） */
    @Volatile
    private var appContext: Context? = null

    // ---- 服务状态 ----

    sealed interface State {
        data object Unavailable : State           // Native 库不可用
        data object Stopped : State                // 服务未启动
        data object Starting : State               // 启动中
        data object Loading : State                // 模型加载中
        data class Running(
            val port: Int,
            val modelName: String,
            val activeConnections: Int,
            val totalRequests: Long,
            val pendingInference: Int,
            val activeListeners: List<String>,
            /** 各入口的 accept 健康度：label -> accepting / stopped */
            val entryStatus: Map<String, String> = emptyMap()
        ) : State
        data class Failed(val message: String) : State
    }

    @Volatile
    var state: State = State.Unavailable
        private set

    @Volatile
    private var service: GutsyDecisionService? = null

    @Volatile
    private var supervisor: Thread? = null

    @Volatile
    private var running = false

    /**
     * 是否正处在「启动流程」中（模型加载 + 服务监听）。
     *
     * 必须单独用一个标记，不能只看 [state]：模型加载期间 state 是 `Loading`，
     * 而启动入口有两处（MainActivity 的自动恢复、ProxyService.launch 的顺带拉起），
     * 只要判据漏掉 Loading，第二路就会挤进来再建一个 GutsyDecisionService ——
     * 端口 bind 直接 EADDRINUSE，失败分支又会把模型 release 掉，
     * 于是**正在跑推理的线程踩到已释放的模型**（线上实测 SIGSEGV 崩溃）。
     */
    @Volatile
    private var starting = false

    /** 启动/停止代次：用于淘汰过期的启动协程（避免"停了又自己起来"） */
    private val generation = java.util.concurrent.atomic.AtomicInteger(0)

    /** ZT 监听器当前是否已挂载 */
    @Volatile
    private var ztListenerMounted = false

    /** 决策服务是否在运行 */
    val isRunning: Boolean
        get() = state is State.Running

    // ---- 对外操作 ----

    /**
     * 初始化：检查 native 库可用性
     */
    fun prepare(ctx: Context) {
        val available = GutsyInferenceEngine.ensureNative()
        state = if (available) State.Stopped else State.Unavailable
        if (!available) {
            Log.w(TAG, "gutsy native 不可用: ${GutsyNative.getLoadError()}")
        }
    }

    /**
     * 启动决策服务
     *
     * 步骤：
     * 1. 加载当前选中的模型
     * 2. 启动 HTTP 服务（系统 socket 入口）
     * 3. 启动监督线程（ZT 入口挂载/摘除 + 状态刷新）
     * 4. 如果设置了自动加入默认 ZT 网络，确保已加入
     */
    fun start(ctx: Context) {
        // 幂等：Starting / Loading / Running 三个阶段都不允许第二路进入
        val gen: Int
        synchronized(this) {
            if (starting || state is State.Running) return
            starting = true
            gen = generation.incrementAndGet()
        }

        appContext = ctx.applicationContext
        state = State.Starting

        // 记录用户意图：希望决策服务运行
        RunState.setGutsyDesired(ctx, true)
        // 启动前置位「正在启动」标记：若这次启动过程中进程死掉（Java 崩溃或 native
        // SIGSEGV），下次冷启动就能识别出来并跳过自动恢复，避免一打开就闪退的死循环。
        RunState.setGutsyBootPending(ctx, true)

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val variant = GutsyModelManager.getSelectedModel(ctx)

                // 检查模型是否已下载
                if (!GutsyModelManager.isModelDownloaded(ctx, variant)) {
                    val msg = "模型 ${variant.displayName} 未下载，请先下载模型"
                    state = State.Failed(msg)
                    log?.warn("Gutsy 启动失败：$msg")
                    return@launch
                }

                state = State.Loading

                // 加载模型
                val loadOk = try {
                    GutsyInferenceEngine.loadModel(ctx, variant)
                } catch (t: Throwable) {
                    val msg = "模型加载失败: ${t.message}"
                    state = State.Failed(msg)
                    log?.error("Gutsy 模型加载失败：${t.message}")
                    return@launch
                }

                if (!loadOk) {
                    val msg = "模型加载失败，请检查模型文件完整性"
                    state = State.Failed(msg)
                    log?.error("Gutsy 模型加载失败")
                    return@launch
                }

                // 加载模型是几百毫秒的 await 点：这期间用户可能已经点了「停止」。
                // 代次不一致说明这一轮已经作废，绝不能继续往下建服务，
                // 否则会出现「停了又自己起来」的幽灵服务。
                if (generation.get() != gen) {
                    log?.warn("决策服务启动已被新一轮操作取代，本轮中止")
                    return@launch
                }

                // 启动 HTTP 服务（带 API Key 鉴权）
                val ctxRef = appContext
                val svc = GutsyDecisionService(
                    port = GUTSY_SERVICE_PORT,
                    apiKeyValidator = { authHeader ->
                        ctxRef?.let { GutsyModelManager.checkApiKey(it, authHeader) } ?: false
                    },
                    // 请求链路日志同时进「日志」页，真机排查不用再连 adb
                    logger = log
                )
                val err = svc.start()
                if (err != null) {
                    // ★ 这里**绝对不能** release 模型。
                    // 走到这一步通常是端口被占（另一路启动/上一实例还没退干净），
                    // 而那个"另一路"很可能正在用同一个模型推理；
                    // 一旦 release，推理线程就会踩到已释放的 llama 对象直接 SIGSEGV。
                    // 模型留着无害，下次启动会复用它。
                    state = State.Failed(err)
                    log?.error("Gutsy 服务启动失败：$err")
                    return@launch
                }

                service = svc
                running = true
                ztListenerMounted = false

                log?.info(
                    "Gutsy 决策服务已启动 · 端口 $GUTSY_SERVICE_PORT · 模型 ${variant.displayName}"
                )
                log?.info(
                    "决策入口状态：" + svc.entryStatus().entries.joinToString(" ") {
                        "${it.key}=${it.value}"
                    }
                )

                // 确保默认 ZT 网络已加入（如果开启了自动加入）
                if (GutsyModelManager.isZTAutoJoin(ctx)) {
                    ensureDefaultNetworkJoined(ctx)
                }

                // 启动监督线程
                startSupervisor()

                refreshState()

                // 注意：这里**故意不做自动预热**。
                // 曾经加过一发后台预热（把 llama.cpp 首帧 decode 的开销挪出真实请求），
                // 但它等于在"启动决策服务"这条路径上立刻压一次 native 推理 ——
                // 一旦 native 侧有问题，闪退就从"第一次请求"提前到"一打开 App"，
                // 代价远大于收益。等 native 链路彻底稳定后再说。

            } catch (t: Throwable) {
                state = State.Failed("启动异常: ${t.message}")
                Log.e(TAG, "启动异常", t)
            } finally {
                // 走到这里说明启动流程正常结束（无论成功还是"失败但没崩"）。
                // 只有仍是最新一轮时才清标记——否则会把新一轮的 starting 误清掉。
                if (generation.get() == gen) {
                    starting = false
                    RunState.setGutsyBootPending(ctx, false)
                }
            }
        }
    }

    /**
     * 停止决策服务
     */
    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        starting = false
        generation.incrementAndGet()

        // 记录用户意图：不希望决策服务运行（仅在有 appContext 时记录，避免初始化阶段误写）
        appContext?.let { RunState.setGutsyDesired(it, false) }

        stopSupervisor()

        service?.stop()
        service = null
        ztListenerMounted = false

        GutsyInferenceEngine.release()

        state = if (GutsyInferenceEngine.ensureNative()) State.Stopped else State.Unavailable
        log?.info("Gutsy 决策服务已停止")
    }

    /**
     * 切换模型
     */
    fun switchModel(ctx: Context, variant: GutsyModelVariant) {
        if (!GutsyModelManager.isModelDownloaded(ctx, variant)) {
            log?.warn("切换模型失败：${variant.displayName} 未下载")
            return
        }

        GutsyModelManager.setSelectedModel(ctx, variant)

        if (running) {
            CoroutineScope(Dispatchers.IO).launch {
                val ok = GutsyInferenceEngine.loadModel(ctx, variant)
                if (ok) {
                    log?.info("已切换模型: ${variant.displayName}")
                    refreshState()
                } else {
                    log?.error("模型切换失败")
                }
            }
        }
    }

    /** 刷新状态快照（UI 调用） */
    fun refreshState() {
        val svc = service
        if (svc == null || !running) {
            state = when {
                !GutsyInferenceEngine.ensureNative() -> State.Unavailable
                else -> State.Stopped
            }
            return
        }

        val stats = svc.getStats()
        state = State.Running(
            port = GUTSY_SERVICE_PORT,
            modelName = GutsyInferenceEngine.currentModelName,
            activeConnections = stats.activeConnections,
            totalRequests = stats.totalRequests,
            pendingInference = stats.pendingInference,
            activeListeners = svc.activeListeners(),
            entryStatus = svc.entryStatus()
        )
    }

    // ---- 默认 ZeroTier 网络 ----

    /**
     * 确保默认 ZeroTier 网络已加入
     */
    private fun ensureDefaultNetworkJoined(ctx: Context) {
        val netId = GUTSY_DEFAULT_NETWORK_ID
        val currentNetworks = ZeroTierRuntime.networks()
        if (currentNetworks.contains(netId)) {
            Log.d(TAG, "默认 ZT 网络已加入: $netId")
            return
        }

        // 加入网络
        val result = ZeroTierRuntime.join(ctx, netId)
        if (result == null) {
            log?.info("已加入决策服务默认 ZT 网络: $netId")
        } else {
            log?.warn("加入默认 ZT 网络失败: $result")
        }
    }

    // ---- ZeroTier 入口同步 ----

    /**
     * 挂载 ZeroTier 入口
     */
    private fun attachZtListener(): Boolean {
        val svc = service ?: return false
        if (ztListenerMounted) return true

        if (!ZeroTierRuntime.isNodeReady) {
            return false
        }

        val listener = try {
            ZtListener(port = GUTSY_SERVICE_PORT, bindAddr = null)
        } catch (t: Throwable) {
            log?.warn("Gutsy ZT 监听器创建失败：${t.message}")
            return false
        }

        if (!svc.addListener(listener)) {
            runCatching { listener.close() }
            return false
        }

        ztListenerMounted = true
        log?.info("Gutsy ZeroTier 入口已就绪 · 端口 $GUTSY_SERVICE_PORT")
        return true
    }

    private fun detachZtListener() {
        if (!ztListenerMounted) return
        ztListenerMounted = false
        service?.removeListener("zerotier")
        log?.info("Gutsy ZeroTier 入口已摘除")
    }

    // ---- 监督线程 ----

    private fun startSupervisor() {
        if (supervisor?.isAlive == true) return
        supervisor = Thread({ superviseLoop() }, "gutsy-supervisor").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopSupervisor() {
        supervisor?.interrupt()
        supervisor = null
    }

    /**
     * 监督线程：
     * - 刷新服务状态
     * - 根据 ZeroTier 状态挂载/摘除 ZT 入口
     * - **检查各入口的 accept 循环是否还活着**（死了就重挂）
     *
     * 最后这条是实打实的坑：accept 线程一退出，端口仍然处于 listen 状态，
     * TCP 三次握手照常完成（客户端以为连上了），但没有任何线程去 accept，
     * 于是请求永远得不到响应 —— 客户端只能等到超时，日志里一片空白。
     */
    private fun superviseLoop() {
        var lastAttachAttempt = 0L
        while (running) {
            try {
                // 刷新状态
                refreshState()

                val svc = service
                if (svc != null) {
                    val health = svc.acceptHealth()

                    // 系统 socket 入口死了 → 直接重建监听器
                    if (health["socket"] == false) {
                        log?.error("决策服务系统入口已停止接受连接，正在重建…")
                        svc.rebindSocket()
                    }

                    // ZT 入口死了 → 摘除并允许下一轮重挂
                    if (ztListenerMounted && health["zerotier"] == false) {
                        log?.warn("决策服务 ZeroTier 入口已停止接受连接，正在重挂…")
                        detachZtListener()
                    }
                }

                // 同步 ZeroTier 入口
                // 判据：ZeroTier 节点就绪 + 至少有一个已加入的网络
                // （自动加入的开关在启动时已经决定了网络是否被加入）
                val shouldMount = ZeroTierRuntime.isNodeReady &&
                    ZeroTierRuntime.networks().isNotEmpty()

                val isMounted = ztListenerMounted

                if (shouldMount && !isMounted) {
                    val now = System.currentTimeMillis()
                    // 失败退避：避免频繁尝试
                    if (now - lastAttachAttempt > 10_000L) {
                        lastAttachAttempt = now
                        val ok = attachZtListener()
                        if (!ok) {
                            Log.d(TAG, "ZT 入口挂载尝试失败，稍后重试")
                        }
                    }
                } else if (!shouldMount && isMounted) {
                    detachZtListener()
                }

                Thread.sleep(5000)
            } catch (_: InterruptedException) {
                return
            } catch (t: Throwable) {
                Log.e(TAG, "监督线程异常: ${t.message}", t)
            }
        }
    }
}
