package com.freeapi.proxy.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.freeapi.proxy.ConfigStore
import com.freeapi.proxy.ProxyRuntime
import com.freeapi.proxy.RunState
import com.freeapi.proxy.gutsy.GutsyServiceRuntime

/**
 * 守护巡检：定时检查服务是否还活着，掉线就拉起来，然后重新排下一次闹钟。
 *
 * 同时巡检两个独立服务：
 * 1. **代理服务**（ProxyService + ProxyRuntime）—— 走前台服务 + ProxyEngine
 * 2. **决策服务**（GutsyServiceRuntime）—— 进程内运行，依赖 ProxyService 的保活环境
 *
 * 两者共用同一个闹钟巡检链路和同一个前台服务的保活环境：
 * 只要 ProxyService 活着（前台服务 + 唤醒锁），决策服务就能在同一进程里被守护线程拉起。
 *
 * 注意 Android 12+ 的后台 FGS 启动限制：从后台（闹钟广播）启动前台服务需要豁免，
 * 「已在电池优化白名单」正是豁免条件之一——这就是为什么界面里必须引导用户去授权。
 * 没授权时会抛 ForegroundServiceStartNotAllowedException，这里捕获并记日志。
 */
class WatchdogReceiver : BroadcastReceiver() {

    override fun onReceive(ctx: Context, intent: Intent?) {
        val app = ctx.applicationContext
        Wake.acquire(app, LOCK, 60_000L)
        try {
            val cfg = ConfigStore.load(app)
            if (!cfg.watchdogEnabled) return

            // ---- 巡检代理服务 ----
            val proxyOk = ProxyRuntime.isRunning && ProxyService.isAlive
            if (!proxyOk && RunState.proxyDesired(app)) {
                if (!ProxyRuntime.isRunning) {
                    ProxyRuntime.log.warn("守护巡检：代理未在运行，正在拉起")
                } else {
                    ProxyRuntime.log.warn("守护巡检：代理在跑但前台服务已丢，正在补起")
                }
                runCatching {
                    ContextCompat.startForegroundService(
                        app,
                        Intent(app, ProxyService::class.java).setAction(ProxyService.ACTION_START),
                    )
                }.onFailure {
                    ProxyRuntime.log.error(
                        "守护拉起代理失败（多为未加入电池优化白名单）：" +
                            "${it.javaClass.simpleName}: ${it.message}"
                    )
                }
            }

            // ---- 巡检决策服务 ----
            // 决策服务是进程内的，只要 ProxyService 活着、用户希望它运行，
            // 且它当前没在跑，就把它拉起来。不需要再起一个前台服务。
            if (RunState.gutsyDesired(app) && !GutsyServiceRuntime.isRunning) {
                val state = GutsyServiceRuntime.state
                if (state !is GutsyServiceRuntime.State.Starting &&
                    state !is GutsyServiceRuntime.State.Loading) {
                    ProxyRuntime.log.warn("守护巡检：决策服务未在运行，正在拉起")
                    // 确保 native 已准备
                    GutsyServiceRuntime.prepare(app)
                    // 异步启动（加载模型可能比较耗时，不要阻塞广播）
                    GutsyServiceRuntime.start(app)
                }
            }
        } finally {
            // 无论成败都重排下一次，别让巡检链断掉
            ProxyScheduler.armWatchdog(app)
            Wake.release(LOCK)
        }
    }

    companion object {
        const val ACTION_TICK = "com.freeapi.proxy.action.WATCHDOG"
        private const val LOCK = "watchdog"
    }
}
