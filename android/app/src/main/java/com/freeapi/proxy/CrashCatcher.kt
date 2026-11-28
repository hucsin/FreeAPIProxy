package com.freeapi.proxy

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 崩溃自捕获 + 落盘。
 *
 * 为什么需要它：以前 App 崩了之后**什么都没留下** —— 内存日志缓冲随进程消失，
 * 用户能拿到的只有"闪退"两个字。装了这个之后，下一次冷启动会把上次的崩溃
 * 摘要喂进 [com.freeapi.proxy.core.ProxyLog]，「设置 → 日志」页就能直接看到，
 * 不用连 adb。
 *
 * 覆盖范围要说清楚：
 * - **Java/Kotlin 未捕获异常** → 这里能完整抓到栈。
 * - **Native 崩溃（SIGSEGV/SIGABRT，例如 llama.cpp 里挂掉）** → Java 层抓不到，
 *   只能靠 `adb logcat -b crash`。不过那种情况下 [RunState] 的
 *   `gutsyBootPending` 标记会留在 true，下次启动能识别出"上次是启动决策服务时死的"。
 */
object CrashCatcher {

    private const val TAG = "FreeAPI"
    private const val FILE_NAME = "last-crash.txt"

    @Volatile
    private var installed = false

    /** 安装全局未捕获异常处理器（幂等，尽早在 Application/Activity.onCreate 里调用）。 */
    fun install(ctx: Context) {
        if (installed) return
        installed = true
        val app = ctx.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { write(app, thread, throwable) }
            // 交还给系统默认处理，保持原有的崩溃表现（系统崩溃对话框/重启）
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
    }

    private fun write(ctx: Context, thread: Thread, t: Throwable) {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val text = buildString {
            append("时间: ").append(ts).append('\n')
            append("线程: ").append(thread.name).append('\n')
            append("异常: ").append(t.javaClass.name).append(": ").append(t.message).append('\n')
            append(Log.getStackTraceString(t))
        }
        File(ctx.filesDir, FILE_NAME).writeText(text)
        Log.e(TAG, "崩溃已记录: ${t.javaClass.simpleName}: ${t.message}")
    }

    /** 取出上次崩溃记录（读完即删），没有则返回 null。 */
    fun takeLast(ctx: Context): String? {
        val f = File(ctx.filesDir, FILE_NAME)
        if (!f.exists()) return null
        val text = runCatching { f.readText() }.getOrNull()
        runCatching { f.delete() }
        return text?.takeIf { it.isNotBlank() }
    }
}
