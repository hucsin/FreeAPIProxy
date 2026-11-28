package com.freeapi.proxy.gutsy

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 决策模型下载管理器
 *
 * 负责从 dl.izao.cc/gutsy/ 下载 GGUF 模型文件，支持进度显示、取消、断点续传等。
 * 模型不打包进 APK，用户首次使用时下载。
 *
 * 模型文件存放在 filesDir/gutsy_models/ 目录下。
 */
object GutsyModelManager {

    private const val TAG = "GutsyModelMgr"

    /** 模型子目录名 */
    private const val MODEL_DIR_NAME = "gutsy_models"

    /** SharedPreferences Key */
    private const val PREF_SELECTED_MODEL = "gutsy_selected_model"
    private const val PREF_SERVICE_ENABLED = "gutsy_service_enabled"
    private const val PREF_ZT_AUTO_JOIN = "gutsy_zt_auto_join"
    private const val PREF_API_KEY = "gutsy_api_key"
    private const val PREF_API_KEY_REQUIRED = "gutsy_api_key_required"

    // ---- 下载状态 ----

    enum class DownloadStatus { PENDING, DOWNLOADING, COMPLETED, FAILED, CANCELLED }

    data class DownloadState(
        val status: DownloadStatus = DownloadStatus.PENDING,
        val progress: Int = 0,              // 0-100
        val downloadedBytes: Long = 0,
        val totalBytes: Long = -1,
        val speedMBps: Float = 0f,
        val error: String? = null,
        val modelVariant: GutsyModelVariant? = null
    )

    private val _downloadState = MutableStateFlow(DownloadState())
    val downloadState: StateFlow<DownloadState> = _downloadState.asStateFlow()

    private var downloadJob: Job? = null

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .build()
    }

    // ---- 模型目录 ----

    /** 获取模型目录 */
    fun getModelDir(context: Context): File {
        return File(context.filesDir, MODEL_DIR_NAME).apply { mkdirs() }
    }

    /** 获取指定模型的文件路径 */
    fun getModelFile(context: Context, variant: GutsyModelVariant): File {
        return File(getModelDir(context), variant.fileName)
    }

    // ---- Hexagon DSP skel ----

    /** skel 存放目录（fastrpc 只认真实文件，APK 内 jniLibs 不解压） */
    fun getHtpDir(context: Context): File {
        return File(context.filesDir, "htp").apply { mkdirs() }
    }

    /**
     * 把 assets 里的 DSP skel 释放到 filesDir/htp，返回目录；不可用时返回 null。
     * 文件名必须与 ggml-hexagon 的 URI（libggml-htp-v%s.so）一致。
     */
    fun ensureHtpSkel(context: Context, arch: Int = 79): File? {
        val dir = getHtpDir(context)
        val name = "libggml-htp-v$arch.so"
        val target = File(dir, name)
        if (target.exists() && target.length() > 100_000) return dir
        return try {
            context.assets.open(name).use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            Log.i(TAG, "DSP skel 已释放: ${target.absolutePath} (${target.length()} bytes)")
            dir
        } catch (t: Throwable) {
            Log.w(TAG, "DSP skel 不可用，将退回 CPU: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    /** 检查指定模型是否已下载（文件存在且大小合理） */
    fun isModelDownloaded(context: Context, variant: GutsyModelVariant): Boolean {
        val file = getModelFile(context, variant)
        // GGUF 文件至少要大于 100MB 才算正常（q4 也有几百 MB）
        return file.exists() && file.length() > 100 * 1024 * 1024
    }

    /** 获取已下载模型的大小（字节） */
    fun getModelSize(context: Context, variant: GutsyModelVariant): Long {
        val file = getModelFile(context, variant)
        return if (file.exists()) file.length() else 0
    }

    /** 获取所有已下载的模型变体列表 */
    fun getDownloadedModels(context: Context): List<GutsyModelVariant> {
        return GutsyModelVariant.values().filter { isModelDownloaded(context, it) }
    }

    // ---- 当前选中的模型 ----

    /** 获取当前选中的模型变体 */
    fun getSelectedModel(context: Context): GutsyModelVariant {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val name = prefs.getString(PREF_SELECTED_MODEL, GutsyModelVariant.Q4_K_M.name)
        return try {
            GutsyModelVariant.valueOf(name!!)
        } catch (_: Throwable) {
            GutsyModelVariant.Q4_K_M
        }
    }

    /** 设置当前选中的模型变体（同步写入，确保立即生效） */
    fun setSelectedModel(context: Context, variant: GutsyModelVariant) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_SELECTED_MODEL, variant.name)
            .commit()
    }

    // ---- 服务开关 ----

    fun isServiceEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(PREF_SERVICE_ENABLED, false)
    }

    fun setServiceEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_SERVICE_ENABLED, enabled)
            .apply()
    }

    // ---- ZeroTier 自动加入 ----

    fun isZTAutoJoin(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(PREF_ZT_AUTO_JOIN, true)
    }

    fun setZTAutoJoin(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_ZT_AUTO_JOIN, enabled)
            .apply()
    }

    // ---- API Key 鉴权 ----

    /**
     * 获取当前设置的 API Key。
     * 为空表示未设置（此时是否需要鉴权看 apiKeyRequired）。
     */
    fun getApiKey(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(PREF_API_KEY, "")?.trim().orEmpty()
    }

    /** 设置 API Key */
    fun setApiKey(context: Context, apiKey: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_API_KEY, apiKey.trim())
            .apply()
    }

    /**
     * 是否要求 API Key 鉴权。
     * 默认 true：有 API Key 时必须带 Authorization 头才能调用。
     * 设为 false 则完全开放（局域网/可信环境下用）。
     */
    fun isApiKeyRequired(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(PREF_API_KEY_REQUIRED, true)
    }

    fun setApiKeyRequired(context: Context, required: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_API_KEY_REQUIRED, required)
            .apply()
    }

    /**
     * 校验请求的 API Key 是否有效。
     * 规则：
     * - 如果不要求鉴权（apiKeyRequired=false）→ 直接通过
     * - 如果要求鉴权但未设置 API Key → 拒绝（防止空密码绕开）
     * - Authorization: Bearer <key> 格式匹配 → 通过
     */
    fun checkApiKey(context: Context, authHeader: String?): Boolean {
        if (!isApiKeyRequired(context)) return true

        val expected = getApiKey(context)
        if (expected.isEmpty()) {
            // 要求鉴权但没设 Key → 默认拒绝（安全默认）
            return false
        }

        if (authHeader.isNullOrEmpty()) return false

        val token = authHeader.trim()
            .removePrefix("Bearer ")
            .removePrefix("bearer ")
            .trim()

        return token.isNotEmpty() && token == expected
    }

    // ---- 下载操作 ----

    /**
     * 开始下载指定模型
     */
    fun startDownload(context: Context, variant: GutsyModelVariant) {
        if (_downloadState.value.status == DownloadStatus.DOWNLOADING) {
            Log.w(TAG, "已有下载任务在进行中")
            return
        }

        // 如果模型已下载，直接返回成功
        if (isModelDownloaded(context, variant)) {
            _downloadState.value = DownloadState(
                status = DownloadStatus.COMPLETED,
                progress = 100,
                downloadedBytes = getModelSize(context, variant),
                totalBytes = getModelSize(context, variant),
                modelVariant = variant
            )
            return
        }

        downloadJob?.cancel()

        val dir = getModelDir(context)
        val outFile = getModelFile(context, variant)
        val tmpFile = File(dir, "${variant.fileName}.tmp")

        _downloadState.value = DownloadState(
            status = DownloadStatus.DOWNLOADING,
            modelVariant = variant,
            downloadedBytes = if (tmpFile.exists()) tmpFile.length() else 0
        )

        downloadJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                val url = "$GUTSY_DOWNLOAD_BASE_URL/${variant.fileName}"
                Log.d(TAG, "开始下载: $url")

                val requestBuilder = Request.Builder().url(url).get()

                // 断点续传：如果临时文件存在，设置 Range 头
                val existingBytes = if (tmpFile.exists()) tmpFile.length() else 0
                if (existingBytes > 0) {
                    requestBuilder.header("Range", "bytes=$existingBytes-")
                    Log.d(TAG, "断点续传: 已有 $existingBytes bytes")
                }

                val request = requestBuilder.build()

                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful && response.code != 206) {
                        // 如果服务器不支持 Range，删除临时文件重新下载
                        if (response.code == 416 && existingBytes > 0) {
                            tmpFile.delete()
                            val fullRequest = Request.Builder().url(url).get().build()
                            httpClient.newCall(fullRequest).execute().use { resp ->
                                if (!resp.isSuccessful) {
                                    throw RuntimeException("HTTP ${resp.code}")
                                }
                                val respBody = resp.body ?: throw RuntimeException("空响应体")
                                doDownload(respBody.byteStream(), tmpFile, outFile,
                                    0, respBody.contentLength(), variant)
                            }
                            return@use
                        }
                        throw RuntimeException("HTTP ${response.code}")
                    }

                    val body = response.body ?: throw RuntimeException("空响应体")
                    val contentLength = body.contentLength()

                    // 206 表示部分内容（断点续传成功），200 表示完整内容
                    val totalBytes = if (response.code == 206 && existingBytes > 0) {
                        existingBytes + contentLength
                    } else {
                        contentLength
                    }

                    doDownload(body.byteStream(), tmpFile, outFile,
                        existingBytes, totalBytes, variant)
                }
            } catch (e: Exception) {
                Log.e(TAG, "下载失败: ${e.message}", e)
                _downloadState.value = _downloadState.value.copy(
                    status = DownloadStatus.FAILED,
                    error = e.message ?: "下载失败"
                )
            }
        }
    }

    private fun doDownload(
        input: java.io.InputStream,
        tmpFile: File,
        outFile: File,
        initialBytes: Long,
        totalBytes: Long,
        variant: GutsyModelVariant
    ) {
        tmpFile.parentFile?.mkdirs()
        val outputStream = if (initialBytes > 0) {
            tmpFile.outputStream().use { it.close() } // 不，应该追加
            java.io.FileOutputStream(tmpFile, true)
        } else {
            tmpFile.outputStream()
        }

        var downloaded = initialBytes
        val buffer = ByteArray(128 * 1024)
        var lastTick = System.currentTimeMillis()
        var lastDownloaded = initialBytes

        input.use { inp ->
            outputStream.use { out ->
                var read: Int
                while (inp.read(buffer).also { read = it } != -1) {
                    out.write(buffer, 0, read)
                    downloaded += read

                    val now = System.currentTimeMillis()
                    if (now - lastTick >= 500) {
                        val elapsed = (now - lastTick) / 1000f
                        val deltaMB = (downloaded - lastDownloaded) / (1024f * 1024f)
                        val speed = if (elapsed > 0) deltaMB / elapsed else 0f

                        val progress = if (totalBytes > 0)
                            ((downloaded * 100) / totalBytes).toInt().coerceIn(0, 100)
                        else 0

                        _downloadState.value = _downloadState.value.copy(
                            progress = progress,
                            downloadedBytes = downloaded,
                            totalBytes = totalBytes,
                            speedMBps = speed
                        )

                        lastTick = now
                        lastDownloaded = downloaded
                    }
                }
                out.flush()
            }
        }

        // 下载完成，重命名
        if (!tmpFile.renameTo(outFile)) {
            tmpFile.delete()
            throw RuntimeException("文件重命名失败")
        }

        _downloadState.value = DownloadState(
            status = DownloadStatus.COMPLETED,
            progress = 100,
            downloadedBytes = outFile.length(),
            totalBytes = outFile.length(),
            modelVariant = variant
        )

        Log.d(TAG, "下载完成: ${outFile.absolutePath}, ${outFile.length()} bytes")
    }

    /** 取消下载 */
    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        val current = _downloadState.value
        if (current.status == DownloadStatus.DOWNLOADING) {
            _downloadState.value = current.copy(
                status = DownloadStatus.CANCELLED,
                error = "已取消"
            )
        }
    }

    /** 删除指定模型 */
    fun deleteModel(context: Context, variant: GutsyModelVariant): Boolean {
        val file = getModelFile(context, variant)
        val tmpFile = File(getModelDir(context), "${variant.fileName}.tmp")
        var success = true
        if (file.exists() && !file.delete()) success = false
        if (tmpFile.exists()) tmpFile.delete()

        // 如果删除的是当前选中的模型，且没有其他已下载模型，重置选中状态
        if (getSelectedModel(context) == variant && getDownloadedModels(context).isEmpty()) {
            // 保留设置，只是模型没了
        }

        return success
    }

    private const val PREFS_NAME = "gutsy_model_prefs"
}
