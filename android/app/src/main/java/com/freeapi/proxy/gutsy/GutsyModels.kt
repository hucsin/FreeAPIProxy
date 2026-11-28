package com.freeapi.proxy.gutsy

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

/**
 * gutsy 决策结果（与 GutsyClient / gutsy-inference 逐字同构）
 */
data class GutsyResult(
    val model: String = "",
    val answers: Map<String, GutsyAnswer> = emptyMap(),
    val usage: GutsyUsage? = null,
    val timing: GutsyTiming? = null,
    val calibration: GutsyCalibration? = null
)

data class GutsyAnswer(
    val type: String = "",
    val confidence: Double = 0.0,
    val probabilities: Map<String, Double> = emptyMap(),
    // choice 类型
    val choice: String? = null,
    val margin: Double? = null,
    // noul 类型
    val noul: Double? = null,
    // score 类型
    val level: String? = null,
    val expected: Double? = null,
    // 诊断
    val entropy: Double? = null,
    // shortlist 信息
    val shortlist: GutsyShortlist? = null,
    val reject: Double? = null
)

data class GutsyUsage(
    val input_tokens: Int = 0,
    val evaluated_tokens: Int = 0,
    val cached_tokens: Int = 0,
    val output_tokens: Int = 0,
    val decision_count: Int = 0
)

data class GutsyTiming(
    val total_ms: Double = 0.0,
    val per_field_ms: List<Double> = emptyList()
)

data class GutsyCalibration(
    val method: String = "",
    val temperature: Double = 0.0
)

data class GutsyShortlist(
    val rounds: Int = 0,
    val model_calls: Int = 0
)

/**
 * 可用的 GGUF 模型变体
 */
enum class GutsyModelVariant(
    val fileName: String,
    val displayName: String,
    val description: String,
    /** 预估文件大小（字节），用于显示下载进度 */
    val estimatedSize: Long
) {
    Q8_0(
        fileName = "gutsy-0.8b-v04-q8_0.gguf",
        displayName = "Q8_0 (高精度)",
        description = "8-bit 量化，精度最高，约 850MB",
        estimatedSize = 850 * 1024 * 1024L
    ),
    Q4_K_M(
        fileName = "gutsy-0.8b-v04-q4_k_m.gguf",
        displayName = "Q4_K_M (均衡)",
        description = "4-bit k-quant 量化，速度与精度均衡，约 500MB",
        estimatedSize = 500 * 1024 * 1024L
    ),
    /**
     * Q4_0：llama.cpp 的 4x4 重排（repack）+ i8mm 路径唯一能吃满的格式。
     * 8 Elite 上 prefill 比 Q4_K_M 再快约 1.3-1.6 倍（k-quant 不走 repack/i8mm）。
     * 精度略低于 Q4_K_M，决策场景可用；对精度敏感时选 Q8_0/Q4_K_M。
     */
    Q4_0(
        fileName = "gutsy-0.8b-v04-q4_0.gguf",
        displayName = "Q4_0 (最快)",
        description = "4-bit 4x4 重排，配合 i8mm 最快，约 450MB",
        estimatedSize = 450 * 1024 * 1024L
    );

    companion object {
        fun fromFileName(name: String): GutsyModelVariant? =
            values().find { it.fileName == name }
    }
}

/** 模型下载基础 URL */
const val GUTSY_DOWNLOAD_BASE_URL = "http://dl.izao.cc/gutsy"

/** 默认 ZeroTier 网络 ID（决策服务默认加入的网络） */
const val GUTSY_DEFAULT_NETWORK_ID = "cf719fd5405537b3"

/** 决策服务监听端口 */
const val GUTSY_SERVICE_PORT = 7543

/**
 * 解析 JSON 结果为 GutsyResult
 */
fun parseGutsyResult(json: String): GutsyResult {
    val gson = Gson()
    val type = object : TypeToken<GutsyResult>() {}.type
    return gson.fromJson(json, type)
}

/**
 * 问题定义 Map 序列化为 JSON
 */
fun questionsToJson(questions: Map<String, Map<String, Any>>): String {
    val gson = Gson()
    return gson.toJson(questions)
}

/**
 * state 序列化为 JSON（字符串直接返回，其他类型用 Gson 序列化）
 */
fun stateToJson(state: Any): String {
    return when (state) {
        is String -> state
        else -> Gson().toJson(state)
    }
}
