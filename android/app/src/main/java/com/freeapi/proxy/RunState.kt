package com.freeapi.proxy

import android.content.Context
import android.content.SharedPreferences

/**
 * 「运行意图」持久化 —— 用户**希望**代理/决策服务处于运行状态吗？
 *
 * 刻意与 [ConfigStore] 分开存，原因很具体：
 * 配置页保存时是**全量覆写**（`ConfigStore.save` 把每个字段都写一遍）。
 * 如果把运行意图塞进 [ProxyConfig]，用户在配置页改个端口就会连带把它覆写成
 * 载入时的旧值 —— 意图被静默抹掉，而问题要到下次 App 被杀后才暴露。
 * 配置是"静态参数"，意图是"动态状态"，两者生命周期不同，不该同住。
 *
 * **为什么需要它**：MIUI / HyperOS 的「划掉任务」「一键清理」等价于 `force-stop` ——
 * 杀进程、撤销全部 AlarmManager 闹钟、清通知、标记 stopped。此后 App 收不到任何广播，
 * 守护闹钟与 `START_STICKY` 全部失效。**除"用户主动再次打开 App"外，
 * 没有任何第二条自愈路径**。所以打开 App 时必须知道自己该不该把服务拉起来。
 */
object RunState {

    private const val PREF = "freeapi_run_state"
    private const val KEY_PROXY_DESIRED = "proxyDesired"
    private const val KEY_GUTSY_DESIRED = "gutsyDesired"
    private const val KEY_GUTSY_BOOT_PENDING = "gutsyBootPending"

    /**
     * 用户是否希望代理运行。
     *
     * 写入时机只认「用户的明确动作」：
     * - 点「启动代理」/「重启」 → true
     * - 点「停止代理」/ 通知栏「停止」 → false
     *
     * **不**在服务销毁时改写：进程被系统杀死时 [android.app.Service.onDestroy]
     * 未必执行，就算执行了也分不清"用户主动停"还是"系统回收"，改写只会丢意图。
     */
    fun proxyDesired(ctx: Context): Boolean =
        sp(ctx).getBoolean(KEY_PROXY_DESIRED, false)

    fun setProxyDesired(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean(KEY_PROXY_DESIRED, on).apply()
    }

    /**
     * 用户是否希望决策服务运行。
     *
     * 与代理独立控制，共用同一套保活策略（守护巡检、开机自启、唤醒锁）。
     * 写入时机同样只认用户的明确动作：启动/停止决策服务按钮。
     */
    fun gutsyDesired(ctx: Context): Boolean =
        sp(ctx).getBoolean(KEY_GUTSY_DESIRED, false)

    fun setGutsyDesired(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean(KEY_GUTSY_DESIRED, on).apply()
    }

    /**
     * 决策服务是否正卡在"启动中"。
     *
     * 存在的唯一目的：**防崩溃循环**。启动决策服务要加载几百 MB 的模型并进 native
     * 推理，一旦在这个过程里进程死掉（Java 崩溃或 native SIGSEGV），
     * `gutsyDesired` 仍然是 true —— 下次冷启动会再次自动拉起、再次闪退，
     * 用户连 App 都进不去。所以启动前置位、正常结束清位；
     * 下次启动发现它还是 true，就说明"上次是在启动决策服务时挂的"，
     * 这一次跳过自动恢复，让用户能正常打开 App。
     */
    fun gutsyBootPending(ctx: Context): Boolean =
        sp(ctx).getBoolean(KEY_GUTSY_BOOT_PENDING, false)

    fun setGutsyBootPending(ctx: Context, pending: Boolean) {
        sp(ctx).edit().putBoolean(KEY_GUTSY_BOOT_PENDING, pending).apply()
    }

    private fun sp(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
}
