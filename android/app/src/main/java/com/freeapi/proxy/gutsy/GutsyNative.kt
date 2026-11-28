package com.freeapi.proxy.gutsy

/**
 * gutsy 决策模型 JNI 绑定（llama.cpp 后端）
 *
 * 接口与 gutsy-inference / gutsy_agent.py 的 system_one 逐字同构：
 *   state + questions -> answers（校准后的概率分布）
 *
 * Native 库：libgutsy-native.so（依赖 libllama.so / libggml*.so / libc++_shared.so）
 */
class GutsyNative {

    companion object {
        private var loaded = false
        private var loadError: String? = null

        /**
         * 加载原生库。调用任何 native 方法前必须先确保加载成功。
         * 幂等：重复调用安全。
         */
        @Synchronized
        fun ensureLoaded(): Boolean {
            if (loaded) return loadError == null
            try {
                System.loadLibrary("gutsy-native")
                loaded = true
                loadError = null
            } catch (t: Throwable) {
                loadError = "${t.javaClass.simpleName}: ${t.message}"
                loaded = true // 标记为已尝试，避免反复重试
            }
            return loadError == null
        }

        fun getLoadError(): String? = loadError
    }

    // ---- Native 方法 ----

    /**
     * 加载 GGUF 模型。
     * @param modelPath 模型文件绝对路径
     * @param nCtx 上下文长度，0 表示用默认值（2048）
     * @return 是否加载成功
     */
    external fun nativeLoadModel(modelPath: String, nCtx: Int): Boolean

    /** 释放当前加载的模型 */
    external fun nativeRelease()

    /** 当前是否有模型已加载 */
    external fun nativeIsLoaded(): Boolean

    /** 设置温度（校准用） */
    external fun nativeSetTemperature(temp: Float)

    /** 获取当前加载的模型名 */
    external fun nativeGetModelName(): String

    /**
     * system_one 决策接口
     *
     * @param stateJson state 的 JSON 字符串（可以是字符串或对象）
     * @param questionsJson questions 的 JSON 字符串（Map<String, Question>）
     * @return 结果 JSON 字符串，包含 model / answers / usage / timing / calibration
     */
    external fun nativeSystemOne(stateJson: String, questionsJson: String): String

    /** 获取最后一次错误信息 */
    external fun nativeGetLastError(): String

    /**
     * FastRPC / Hexagon NPU 探针：返回 JSON 字符串。
     * 用来验证普通 App 能否 dlopen libcdsprpc.so 并开启 unsigned PD。
     * 不依赖 Hexagon SDK，结果挂在 HTTP /v1/hexagon 上。
     */
    external fun nativeProbeFastrpc(): String

    /** 告知 native 侧 fastrpc 的 skel 搜索目录（ADSP_LIBRARY_PATH） */
    external fun nativeSetSkelDir(dir: String)

    /** 诊断：dump 进程 maps 中 ggml/libc++/gutsy 相关行 */
    external fun nativeDumpSoMaps(): String
}
