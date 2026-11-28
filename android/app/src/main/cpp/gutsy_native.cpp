//
//  gutsy_native.cpp — gutsy 决策模型的 Android JNI 绑定
//
//  接口设计与 gutsy-inference / gutsy_agent.py 的 system_one 逐字同构：
//    state + questions -> answers（校准后的概率分布）
//
//  关键优化：
//  - prefix（state 部分）只编码一次，后续每题只追加 suffix（question + options）
//  - 利用 llama.cpp 的 KV cache 快照/恢复（llama_state_get/set）实现 state 复用
//  - 答案取最后一个 token 位置的 logits，在候选字母（A/B/C…）上做 softmax + 温度标定
//

#include <jni.h>
#include <string>
#include <vector>
#include <map>
#include <memory>
#include <mutex>
#include <cmath>
#include <cstring>
#include <sstream>
#include <algorithm>
#include <sys/system_properties.h>
#include <dlfcn.h>

#include "llama.h"
#include "ggml-backend.h"
#include "json.hpp"

#define LOG_TAG "GutsyNative"
#include <android/log.h>
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// 调试/调参入口：Android 上普通 shell 只能写 debug.* 系统属性，
// 因此这里全部用 debug.gutsy.* 读取，缺省值与出厂配置完全一致。
//   adb shell setprop debug.gutsy.threads 8          （运行时生效，免重启）
//   adb shell setprop debug.gutsy.batch 1024         （重启决策服务后生效）
//   adb shell setprop debug.gutsy.ubatch 1024        （同上）
//   adb shell setprop debug.gutsy.fa 1               （同上，开 FlashAttention）
static int gutsy_prop_int(const char* key, int def_value) {
    char value[PROP_VALUE_MAX] = {0};
    if (__system_property_get(key, value) <= 0) return def_value;
    char* end = nullptr;
    long v = strtol(value, &end, 10);
    if (end == value) return def_value;
    return (int)v;
}

static int gutsy_clamp_int(int v, int lo, int hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

// llama.cpp 内部日志转发到 logcat（用于诊断 decode 失败的真实原因）
static void gutsy_llama_log_callback(enum ggml_log_level level, const char* text, void* /*user_data*/) {
    if (!text) return;
    switch (level) {
        case GGML_LOG_LEVEL_ERROR: LOGE("[llama] %s", text); break;
        case GGML_LOG_LEVEL_WARN:  LOGW("[llama] %s", text); break;
        case GGML_LOG_LEVEL_INFO:  LOGI("[llama] %s", text); break;
        default:                   LOGD("[llama] %s", text); break;
    }
}

// 使用 nlohmann json（从 llama.cpp common 中引入）
using json = nlohmann::json;

// ============================================================
// 常量 —— 与 gutsy-inference/prompt.py 逐字一致
// ============================================================

static const char* SYSTEM_PROMPT =
    "You are a decision model. Read the state, then answer the question by choosing "
    "exactly one of the options. Reply with only the letter of your choice.";

static const int MAX_OPTIONS = 16;  // A-P
static const char LABELS[] = "ABCDEFGHIJKLMNOP";

// gutsy 0.8B v0.4 默认温度（保守值 1.2）
static const float DEFAULT_TEMPERATURE = 1.2f;

// 每次取分布时先要多少个 token 的 top-k
static const int N_MIN_PROBS = 256;

// ============================================================
// 工具函数
// ============================================================

static std::string jstring2str(JNIEnv* env, jstring jstr) {
    if (!jstr) return "";
    const char* s = env->GetStringUTFChars(jstr, nullptr);
    std::string result(s);
    env->ReleaseStringUTFChars(jstr, s);
    return result;
}

static jstring str2jstring(JNIEnv* env, const std::string& str) {
    return env->NewStringUTF(str.c_str());
}

static std::string state_text(const json& state) {
    if (state.is_string()) {
        std::string s = state.get<std::string>();
        // trim
        size_t start = s.find_first_not_of(" \t\n\r");
        size_t end = s.find_last_not_of(" \t\n\r");
        if (start == std::string::npos) return "(none)";
        return s.substr(start, end - start + 1);
    }
    std::string s = state.dump(-1, false, false, json::error_handler_t::replace);
    if (s.empty()) return "(none)";
    return s;
}

static std::string build_prefix(const json& state) {
    return std::string("<|im_start|>system\n") + SYSTEM_PROMPT + "<|im_end|>\n"
         + "<|im_start|>user\nState:\n" + state_text(state) + "\n\n";
}

static std::string build_suffix(const std::string& question,
                                const std::vector<std::string>& options) {
    std::string opts;
    for (size_t i = 0; i < options.size(); i++) {
        if (i > 0) opts += "\n";
        opts += std::string(1, LABELS[i]) + ". " + options[i];
    }
    return "Question: " + question +
           "\n\nOptions:\n" + opts +
           "\n\nAnswer with a single letter.<|im_end|>\n"
           "<|im_start|>assistant\n<think>\n\n</think>\n\n";
}

// softmax(logp / T)
static std::vector<float> candidate_softmax(const std::vector<float>& logps, float temperature) {
    size_t n = logps.size();
    if (n == 0) return {};
    float m = *std::max_element(logps.begin(), logps.end());
    std::vector<float> weights(n);
    float total = 0;
    for (size_t i = 0; i < n; i++) {
        float w = std::exp((logps[i] - m) / std::max(temperature, 1e-6f));
        weights[i] = w;
        total += w;
    }
    if (total <= 0) {
        float v = 1.0f / n;
        return std::vector<float>(n, v);
    }
    for (size_t i = 0; i < n; i++) {
        weights[i] /= total;
    }
    return weights;
}

static float concentration(const std::vector<float>& probs) {
    size_t n = probs.size();
    if (n < 2) return 1.0f;
    float p_max = *std::max_element(probs.begin(), probs.end());
    float c = ((float)n * p_max - 1.0f) / ((float)n - 1.0f);
    return std::min(1.0f, std::max(0.0f, c));
}

static float top_margin(const std::vector<float>& probs) {
    if (probs.size() < 2) return 1.0f;
    std::vector<float> s = probs;
    std::sort(s.rbegin(), s.rend());
    return s[0] - s[1];
}

static float norm_entropy(const std::vector<float>& probs) {
    if (probs.size() < 2) return 1.0f;
    float ent = 0;
    for (float p : probs) {
        if (p > 0) {
            ent -= p * std::log(std::max(p, 1e-12f));
        }
    }
    float v = 1.0f - ent / std::log((float)probs.size());
    return std::min(1.0f, std::max(0.0f, v));
}

// ============================================================
// 问题类型展开
// ============================================================

struct QuestionDef {
    std::string id;
    std::string type;      // "choice" | "noul" | "score"
    std::string text;      // question text
    std::vector<std::string> option_labels;  // 给模型看的选项文字
    std::vector<std::string> option_keys;    // 返回给调用方的键
};

static QuestionDef parse_question(const std::string& qid, const json& q) {
    QuestionDef def;
    def.id = qid;
    def.type = q.value("type", std::string("choice"));
    def.text = q.value("instructions", std::string(""));

    json criteria = q.value("criteria", json::object());

    if (def.type == "noul") {
        // yes_no: Yes=A, No=B
        std::string text = def.text;
        if (criteria.is_object()) {
            std::vector<std::string> extra;
            auto add_extra = [&](const char* key, const char* label) {
                if (criteria.contains(key)) {
                    const json& val = criteria[key];
                    std::string desc;
                    if (val.is_string()) desc = val.get<std::string>();
                    else desc = val.dump(-1);
                    if (!desc.empty()) {
                        extra.push_back(std::string(label) + " means: " + desc);
                    }
                }
            };
            add_extra("true", "Yes");
            add_extra("false", "No");
            if (!extra.empty()) {
                text += "\n";
                for (size_t i = 0; i < extra.size(); i++) {
                    if (i > 0) text += "\n";
                    text += extra[i];
                }
            }
        }
        def.text = text;
        def.option_labels = {"Yes", "No"};
        def.option_keys = {"yes", "no"};
    } else if (def.type == "choice") {
        if (criteria.is_array()) {
            for (const auto& c : criteria) {
                std::string s = c.is_string() ? c.get<std::string>() : c.dump(-1);
                def.option_labels.push_back(s);
                def.option_keys.push_back(s);
            }
        } else if (criteria.is_object()) {
            for (auto it = criteria.begin(); it != criteria.end(); ++it) {
                std::string key = it.key();
                std::string desc;
                if (it.value().is_null() || it.value() == "") {
                    desc = key;
                } else if (it.value().is_string()) {
                    desc = it.value().get<std::string>();
                    if (desc.empty() || desc == key) desc = key;
                    else desc = key + ": " + desc;
                } else {
                    desc = key + ": " + it.value().dump(-1);
                }
                def.option_labels.push_back(desc);
                def.option_keys.push_back(key);
            }
        }
    } else if (def.type == "score") {
        if (criteria.is_array()) {
            for (size_t i = 0; i < criteria.size(); i++) {
                std::string label;
                if (criteria[i].is_string()) label = criteria[i].get<std::string>();
                else label = criteria[i].dump(-1);
                def.option_labels.push_back(label);
                def.option_keys.push_back(std::to_string(i));
            }
        } else if (criteria.is_object()) {
            size_t i = 0;
            for (auto it = criteria.begin(); it != criteria.end(); ++it, i++) {
                std::string key = it.key();
                std::string desc;
                if (it.value().is_null() || it.value() == "") {
                    desc = key;
                } else if (it.value().is_string()) {
                    desc = it.value().get<std::string>();
                    if (desc.empty() || desc == key) desc = key;
                    else desc = key + ": " + desc;
                } else {
                    desc = key + ": " + it.value().dump(-1);
                }
                def.option_labels.push_back(desc);
                def.option_keys.push_back(key);
            }
        }
    }

    return def;
}

// ============================================================
// 模型实例管理
// ============================================================

struct GutsyModel {
    llama_model* model = nullptr;
    const llama_vocab* vocab = nullptr;
    llama_context* ctx = nullptr;
    llama_batch batch;
    int n_batch_cap = 0;  // batch 的最大容量
    int n_ctx = 0;
    int n_vocab = 0;
    float temperature = DEFAULT_TEMPERATURE;
    std::string model_name;

    // 缓存的 state prefix token（用于快速恢复）
    std::vector<llama_token> prefix_tokens;
    // KV cache 中 prefix 占用的 token 数
    int prefix_n_tokens = 0;

    // prefix 解码后的序列状态快照（用于每个 question 前恢复）
    // Qwen3.5 有线性注意力/递归层，llama_memory_seq_rm 无法回滚，
    // 必须用 state 快照/恢复（gutsy-inference README 明确说明）。
    std::vector<uint8_t> prefix_state_snapshot;
    bool has_prefix_snapshot = false;

    // label -> token id 映射
    std::vector<llama_token> label_ids;

    bool loaded = false;
    std::string last_error;

    ~GutsyModel() {
        release();
    }

    void release() {
        if (ctx) {
            llama_free(ctx);
            ctx = nullptr;
        }
        if (model) {
            llama_model_free(model);
            model = nullptr;
        }
        vocab = nullptr;
        loaded = false;
    }

    bool load(const std::string& model_path, int n_ctx_override = 0) {
        release();

        // Hexagon skel（libggml-htp-v79.so）必须让 fastrpc 能找到：
        // APK 的 jniLibs 不解压（extractNativeLibs=false），fastrpc 只认真实文件，
        // 所以 Kotlin 侧把 assets 里的 skel 复制到 filesDir/htp，这里把该目录
        // 写进 ADSP_LIBRARY_PATH，fastrpc 的 apps_std_fopen_with_env 会用它搜索。
        {
            const char* skel_dir = getenv("GGML_HEXAGON_SKEL_DIR");
            if (skel_dir && skel_dir[0]) {
                setenv("ADSP_LIBRARY_PATH", skel_dir, 1);
                LOGI("ADSP_LIBRARY_PATH -> %s", skel_dir);
            }
        }

        // 确保 backend 注册表已初始化（hexagon 作为 GPU 类型设备注册，
        // 前提是 libggml-hexagon.so 与 libggml-htp-v79.so 在应用 lib 目录里）。
        llama_backend_init();

        if (gutsy_prop_int("debug.gutsy.dump_devices", 0) != 0) {
            const int n_dev = (int) ggml_backend_dev_count();
            for (int i = 0; i < n_dev; i++) {
                ggml_backend_dev_t dev = ggml_backend_dev_get(i);
                LOGI("ggml device %d: name=%s desc=%s type=%d", i,
                     ggml_backend_dev_name(dev),
                     ggml_backend_dev_description(dev),
                     (int) ggml_backend_dev_type(dev));
            }
        }

        llama_model_params mparams = llama_model_default_params();
        // debug.gutsy.hexagon=1（默认）时尝试把全部层 offload 到 Hexagon NPU；
        // 没有可用 NPU 设备时 llama.cpp 会自动退回 CPU。
        const bool use_hexagon = gutsy_prop_int("debug.gutsy.hexagon", 1) != 0;
        mparams.n_gpu_layers = use_hexagon ? 999 : 0;
        // Android 上不用 mmap，避免各种兼容性问题
        mparams.load_mode = LLAMA_LOAD_MODE_NONE;

        model = llama_model_load_from_file(model_path.c_str(), mparams);
        if (!model) {
            last_error = "Failed to load model: " + model_path;
            LOGE("%s", last_error.c_str());
            return false;
        }

        vocab = llama_model_get_vocab(model);
        n_vocab = llama_vocab_n_tokens(vocab);

        // batch 大小：512 足够覆盖 state+question（超长会自动分段）
        // 可用 debug.gutsy.batch / debug.gutsy.ubatch 调参（重启服务生效）
        const int n_batch_val =
            gutsy_clamp_int(gutsy_prop_int("debug.gutsy.batch", 512), 64, 4096);

        llama_context_params cparams = llama_context_default_params();
        // 决策模型用 2048 ctx 完全够了，省内存
        cparams.n_ctx = n_ctx_override > 0 ? (uint32_t)n_ctx_override : 2048;
        cparams.n_batch = n_batch_val;
        cparams.n_ubatch = gutsy_clamp_int(
            gutsy_prop_int("debug.gutsy.ubatch", n_batch_val), 64, n_batch_val);
        // ★ 关键：每次只取最后一个 token 的 logits，必须限制输出数量。
        //   否则 ggml 会按 n_batch 分配 logits 张量：
        //   1024 × 248320(vocab) × 4B ≈ 1.0 GiB，手机上直接 OOM。
        //   设成 1 后仅需 248320 × 4B ≈ 0.95 MB。
        cparams.n_outputs_max = 1;
        cparams.n_outputs_max_per_seq = 1;
        // CPU 模式下默认禁用 Flash Attention（避免兼容性问题）；
        // debug.gutsy.fa=1 可开启做对比实验
        cparams.flash_attn_type = gutsy_prop_int("debug.gutsy.fa", 0) != 0
            ? LLAMA_FLASH_ATTN_TYPE_AUTO
            : LLAMA_FLASH_ATTN_TYPE_DISABLED;
        cparams.no_perf = true;
        // 默认 8 线程（实测小米15/8 Elite 最优：8线程 2.67s vs 4线程 3.74s@842tok）；
        // debug.gutsy.threads 可覆盖（重启服务生效）
        const int n_threads = gutsy_clamp_int(gutsy_prop_int("debug.gutsy.threads", 8), 1, 16);
        cparams.n_threads = n_threads;
        cparams.n_threads_batch = n_threads;

        ctx = llama_init_from_model(model, cparams);
        if (!ctx) {
            last_error = "Failed to create context";
            LOGE("%s", last_error.c_str());
            return false;
        }

        n_ctx = (int)llama_n_ctx(ctx);

        // 初始化 batch
        batch = llama_batch_init(n_batch_val, 0, 1);
        n_batch_cap = n_batch_val;

        // 预计算 label token id
        for (int i = 0; i < MAX_OPTIONS; i++) {
            char label[2] = {LABELS[i], '\0'};
            std::vector<llama_token> toks(8);
            int n = llama_tokenize(vocab, label, 1, toks.data(), toks.size(), false, false);
            if (n == 1) {
                label_ids.push_back(toks[0]);
            } else {
                // fallback: should not happen for single letters with Qwen tokenizer
                label_ids.push_back(-1);
                LOGE("Label %c is not a single token (got %d)", LABELS[i], n);
            }
        }

        // 提取模型名
        size_t slash = model_path.find_last_of('/');
        std::string basename = (slash == std::string::npos) ? model_path : model_path.substr(slash + 1);
        size_t dot = basename.rfind(".gguf");
        if (dot != std::string::npos) model_name = basename.substr(0, dot);
        else model_name = basename;

        loaded = true;
        LOGD("Model loaded: %s (n_vocab=%d, n_ctx=%d)", model_name.c_str(), n_vocab, n_ctx);
        return true;
    }

    // tokenize 文本
    std::vector<llama_token> tokenize(const std::string& text) {
        std::vector<llama_token> toks(text.size() + 2);
        int n = llama_tokenize(vocab, text.data(), text.size(),
                               toks.data(), (int)toks.size(), false, true);
        if (n < 0) {
            toks.resize(-n);
            n = llama_tokenize(vocab, text.data(), text.size(),
                               toks.data(), (int)toks.size(), false, true);
        }
        if (n > 0) toks.resize(n);
        else toks.clear();
        return toks;
    }

    // 手动填充 batch：把 tokens 全部放进 batch
    // 所有 token 都在 seq_id=0 序列，位置从 pos_start 开始
    // 只有最后一个 token 计算 logits
    // 填充 batch：把 tokens[offset, offset+count) 放进 batch，位置从 pos_start 开始
    // need_logits=true 时只有该 chunk 的最后一个 token 计算 logits
    bool fill_batch_all(llama_batch& b, const std::vector<llama_token>& tokens,
                        size_t offset, size_t count, llama_pos pos_start,
                        bool need_logits) {
        if (count == 0) return false;
        if (offset + count > tokens.size()) {
            LOGE("fill_batch_all: range [%zu,%zu) out of %zu tokens",
                 offset, offset + count, tokens.size());
            return false;
        }
        if ((int32_t)count > n_batch_cap) {
            LOGE("fill_batch_all: %zu tokens > batch capacity %d", count, n_batch_cap);
            return false;
        }
        if ((int64_t)pos_start + (int64_t)count > (int64_t)n_ctx) {
            LOGE("fill_batch_all: pos %d + %zu tokens > n_ctx %d",
                 (int)pos_start, count, n_ctx);
            return false;
        }
        b.n_tokens = (int32_t)count;
        for (size_t j = 0; j < count; j++) {
            b.token[j] = tokens[offset + j];
            b.pos[j] = pos_start + (int32_t)j;
            b.n_seq_id[j] = 1;
            b.seq_id[j][0] = 0;
            b.logits[j] = 0;
        }
        if (need_logits) {
            b.logits[count - 1] = 1;
        }
        return true;
    }

    // 运行前向传播，返回最后一个位置的 logits
    // 注意：这会清空 KV cache，调用方需要重新建立 prefix 快照
    std::vector<float> decode(const std::vector<llama_token>& tokens) {
        llama_memory_clear(llama_get_memory(ctx), true);
        prefix_n_tokens = 0;
        clear_prefix_snapshot();

        if (tokens.empty()) return {};

        LOGD("decode: %zu tokens, batch_cap=%d, n_ctx=%d", tokens.size(), n_batch_cap, n_ctx);

        // 逐段解码：每段最多 n_batch_cap，且保证不越过 n_ctx。
        // 只有最后一段的最后一个 token 需要 logits。
        size_t off = 0;
        while (off < tokens.size()) {
            size_t remain = tokens.size() - off;
            size_t chunk = std::min(remain, (size_t)n_batch_cap);
            bool is_last_chunk = (off + chunk == tokens.size());

            if (!fill_batch_all(batch, tokens, off, chunk, (llama_pos)off, is_last_chunk)) {
                LOGE("decode: fill_batch_all failed at off=%zu chunk=%zu", off, chunk);
                return {};
            }

            int ret = llama_decode(ctx, batch);
            if (ret != 0) {
                LOGE("llama_decode prefix failed: code=%d (off=%zu chunk=%zu, "
                     "1=no KV slot, 2=aborted, -1=invalid batch, <-1=fatal)",
                     ret, off, chunk);
                return {};
            }
            off += chunk;
        }

        prefix_n_tokens = (int)tokens.size();

        // 取最后一个 token 的 logits。
        // llama_get_logits_ith(ctx, i)：i 是「第 i 个有 logits 的输出」索引（ctx->output_ids[i]），
        // 不是 token 位置。最后一段只有末尾 token 的 logits!=0，用 -1 取最后一个。
        float* logits = llama_get_logits_ith(ctx, -1);
        if (!logits) {
            LOGE("decode: llama_get_logits_ith(-1) returned NULL");
            return {};
        }

        return std::vector<float>(logits, logits + n_vocab);
    }

    // 追加 suffix 并获取最后位置的 logits
    // 假设 KV cache 已经有 prefix_len 个 token 了
    std::vector<float> decode_suffix(const std::vector<llama_token>& suffix_tokens,
                                     int prefix_len) {
        if (suffix_tokens.empty()) return {};

        size_t off = 0;
        while (off < suffix_tokens.size()) {
            size_t remain = suffix_tokens.size() - off;
            size_t chunk = std::min(remain, (size_t)n_batch_cap);
            bool is_last_chunk = (off + chunk == suffix_tokens.size());

            if (!fill_batch_all(batch, suffix_tokens, off, chunk,
                                (llama_pos)(prefix_len + (int)off), is_last_chunk)) {
                LOGE("decode_suffix: fill_batch_all failed at off=%zu chunk=%zu", off, chunk);
                return {};
            }

            int ret = llama_decode(ctx, batch);
            if (ret != 0) {
                LOGE("llama_decode suffix failed: code=%d (off=%zu chunk=%zu, prefix=%d)",
                     ret, off, chunk, prefix_len);
                return {};
            }
            off += chunk;
        }

        // 取最后一个 token 的 logits（同上，用 -1）
        float* logits = llama_get_logits_ith(ctx, -1);
        if (!logits) {
            LOGE("decode_suffix: logits NULL");
            return {};
        }

        return std::vector<float>(logits, logits + n_vocab);
    }

    // ---- 序列状态快照（Qwen3.5 递归层不能回滚，只能快照恢复） ----

    // 保存当前序列状态（prefix 解码完成后调用）
    bool save_prefix_snapshot() {
        if (!ctx) return false;
        size_t size = llama_state_seq_get_size(ctx, 0);
        if (size == 0) {
            LOGE("save_prefix_snapshot: state size is 0");
            return false;
        }
        prefix_state_snapshot.resize(size);
        size_t written = llama_state_seq_get_data(
            ctx, prefix_state_snapshot.data(), size, 0);
        if (written == 0) {
            LOGE("save_prefix_snapshot: got 0 bytes");
            has_prefix_snapshot = false;
            return false;
        }
        prefix_state_snapshot.resize(written);
        has_prefix_snapshot = true;
        LOGD("save_prefix_snapshot: %zu bytes (prefix_n_tokens=%d)",
             written, prefix_n_tokens);
        return true;
    }

    // 恢复到 prefix 快照（每个 question 解码前调用）
    bool restore_prefix_snapshot() {
        if (!has_prefix_snapshot || prefix_state_snapshot.empty()) {
            LOGE("restore_prefix_snapshot: no snapshot available");
            return false;
        }
        size_t restored = llama_state_seq_set_data(
            ctx, prefix_state_snapshot.data(), prefix_state_snapshot.size(), 0);
        if (restored == 0) {
            LOGE("restore_prefix_snapshot: failed to restore");
            return false;
        }
        return true;
    }

    void clear_prefix_snapshot() {
        prefix_state_snapshot.clear();
        prefix_state_snapshot.shrink_to_fit();
        has_prefix_snapshot = false;
    }
};

// 全局模型实例（单例）
//
// ★ 为什么是 shared_ptr + mutex，而不是裸 unique_ptr：
//   Java 侧曾经出现过「两路启动并发 → 第二次 bind 失败 → 失败分支 release()」
//   的竞态，于是模型在**另一次 nativeSystemOne 正在跑**的时候被析构掉，
//   下一次 tokenize 直接踩空（实测 SIGSEGV，fault addr 0x158，栈顶在
//   llama_vocab::impl::tokenize），并且 llama_model 的析构自身也会崩。
//   换成 shared_ptr 之后，正在执行的长调用手里握着一份强引用，
//   release() 只是把全局引用丢掉 —— 真正的析构会推迟到最后一个使用者返回，
//   从根上消除了 use-after-free；mutex 只保护「指针的读取/替换」这一瞬间，
//   长调用期间不持锁，因此 UI 线程查询 isLoaded/模型名不会被推理阻塞。
static std::mutex g_model_mutex;
static std::shared_ptr<GutsyModel> g_model;

/** 取一份模型强引用（没有/未加载则返回 nullptr），调用期间对象保证存活 */
static std::shared_ptr<GutsyModel> acquire_model() {
    std::lock_guard<std::mutex> lock(g_model_mutex);
    if (!g_model || !g_model->loaded) return nullptr;
    return g_model;
}

// ============================================================
// JNI 方法实现
// ============================================================

extern "C" {

// Java 类名路径
#define JCLASS "com/freeapi/proxy/gutsy/GutsyNative"

// ---- 加载模型 ----
JNIEXPORT jboolean JNICALL
Java_com_freeapi_proxy_gutsy_GutsyNative_nativeLoadModel(
    JNIEnv* env, jobject /*thiz*/, jstring modelPath, jint nCtx) {

    std::string path = jstring2str(env, modelPath);
    LOGD("Loading model from: %s", path.c_str());

    // 把 llama.cpp 内部日志转发到 logcat，便于诊断
    llama_log_set(gutsy_llama_log_callback, nullptr);

    auto fresh = std::make_shared<GutsyModel>();
    if (!fresh->load(path, nCtx)) {
        return JNI_FALSE;
    }

    std::lock_guard<std::mutex> lock(g_model_mutex);
    // 旧模型在这里被替换：若仍有推理线程持有它的强引用，
    // 析构会推迟到那次调用结束，不会打断它。
    g_model = std::move(fresh);
    return JNI_TRUE;
}

// ---- 释放模型 ----
JNIEXPORT void JNICALL
Java_com_freeapi_proxy_gutsy_GutsyNative_nativeRelease(
    JNIEnv* /*env*/, jobject /*thiz*/) {
    std::shared_ptr<GutsyModel> dropped;
    {
        std::lock_guard<std::mutex> lock(g_model_mutex);
        // 只丢全局引用；正在跑的调用仍持有强引用，等它返回才真正析构
        dropped.swap(g_model);
    }
    if (dropped) {
        LOGD("nativeRelease: 模型已从全局摘下（若仍有推理在跑，析构会延后）");
    }
}

// ---- 是否已加载 ----
JNIEXPORT jboolean JNICALL
Java_com_freeapi_proxy_gutsy_GutsyNative_nativeIsLoaded(
    JNIEnv* /*env*/, jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(g_model_mutex);
    return (g_model && g_model->loaded) ? JNI_TRUE : JNI_FALSE;
}

// ---- 设置温度 ----
JNIEXPORT void JNICALL
Java_com_freeapi_proxy_gutsy_GutsyNative_nativeSetTemperature(
    JNIEnv* /*env*/, jobject /*thiz*/, jfloat temp) {
    std::lock_guard<std::mutex> lock(g_model_mutex);
    if (g_model) {
        g_model->temperature = temp;
    }
}

// ---- 获取模型名 ----
JNIEXPORT jstring JNICALL
Java_com_freeapi_proxy_gutsy_GutsyNative_nativeGetModelName(
    JNIEnv* env, jobject /*thiz*/) {
    std::string name;
    {
        std::lock_guard<std::mutex> lock(g_model_mutex);
        if (g_model) name = g_model->model_name;
    }
    return str2jstring(env, name);
}

// ---- system_one：state + questions -> 结果 JSON ----
JNIEXPORT jstring JNICALL
Java_com_freeapi_proxy_gutsy_GutsyNative_nativeSystemOne(
    JNIEnv* env, jobject /*thiz*/, jstring stateJson, jstring questionsJson) {

    // 取一份强引用：整个推理期间模型不会被别的线程 release 掉（避免 use-after-free）
    std::shared_ptr<GutsyModel> model_ref = acquire_model();
    if (!model_ref) {
        return str2jstring(env, "{\"error\":\"model not loaded\"}");
    }

    GutsyModel* m = model_ref.get();

    // 解析输入
    json state_j, questions_j;
    try {
        std::string state_str = jstring2str(env, stateJson);
        std::string q_str = jstring2str(env, questionsJson);

        // state 可能是字符串也可能是 JSON 对象
        if (!state_str.empty() && state_str[0] == '{') {
            state_j = json::parse(state_str);
        } else if (!state_str.empty() && state_str[0] == '[') {
            state_j = json::parse(state_str);
        } else {
            state_j = state_str;
        }
        questions_j = json::parse(q_str);
    } catch (const std::exception& e) {
        LOGE("JSON parse error: %s", e.what());
        json err;
        err["error"] = std::string("JSON parse error: ") + e.what();
        return str2jstring(env, err.dump());
    }

    // 编译问题列表
    std::vector<QuestionDef> questions;
    for (auto it = questions_j.begin(); it != questions_j.end(); ++it) {
        questions.push_back(parse_question(it.key(), it.value()));
    }

    if (questions.empty()) {
        json err;
        err["error"] = "no questions";
        return str2jstring(env, err.dump());
    }

    // 运行时调线程数（免重启服务）：adb shell setprop debug.gutsy.threads 8
    // llama_set_n_threads 会重建 ggml 线程池，只在值变化时调用一次。
    {
        static int applied_threads = -1;
        const int rt = gutsy_clamp_int(gutsy_prop_int("debug.gutsy.threads", 0), 0, 16);
        if (rt > 0 && rt != applied_threads && m->ctx) {
            applied_threads = rt;
            llama_set_n_threads(m->ctx, rt, rt);
            LOGI("runtime n_threads -> %d", rt);
        }
    }

    auto t_start = std::chrono::high_resolution_clock::now();

    // 1) tokenize prefix（state 部分）
    std::string prefix_text = build_prefix(state_j);
    std::vector<llama_token> prefix_toks = m->tokenize(prefix_text);

    LOGD("Prefix tokens: %zu", prefix_toks.size());

    // 2) 先跑一次 prefix，把 state 编码进 KV cache
    std::vector<float> first_logits = m->decode(prefix_toks);
    if (first_logits.empty()) {
        json err;
        err["error"] = "prefix decode failed";
        return str2jstring(env, err.dump());
    }

    int prefix_len = (int)prefix_toks.size();
    int evaluated_tokens = prefix_len;
    int cached_tokens = 0;

    // 2.5) 保存 prefix 后的序列状态快照
    //      Qwen3.5 含线性注意力/递归层，无法用 seq_rm 回滚，
    //      必须在每题前恢复快照才能复用 state。
    m->prefix_n_tokens = prefix_len;
    bool snapshot_ok = m->save_prefix_snapshot();
    if (!snapshot_ok) {
        LOGW("prefix snapshot failed, falling back to full re-encode per question");
    }

    // 3) 逐题追加 suffix
    json answers_json = json::object();
    std::vector<double> per_field_ms;

    for (const auto& q : questions) {
        auto t_q_start = std::chrono::high_resolution_clock::now();

        std::string suffix_text = build_suffix(q.text, q.option_labels);
        std::vector<llama_token> suffix_toks = m->tokenize(suffix_text);

        std::vector<float> logits;
        if (snapshot_ok) {
            // 恢复 prefix 快照（递归层不能回滚，只能恢复）
            if (!m->restore_prefix_snapshot()) {
                LOGE("restore snapshot failed for question %s", q.id.c_str());
                continue;
            }
            logits = m->decode_suffix(suffix_toks, prefix_len);
        } else {
            // 兜底：整段重新编码 prefix + suffix（慢，但正确）
            std::vector<llama_token> full = prefix_toks;
            full.insert(full.end(), suffix_toks.begin(), suffix_toks.end());
            logits = m->decode(full);
            // decode 会清空 KV，重新建立快照供后续问题使用
            m->prefix_n_tokens = prefix_len;
            // 重新编码 prefix 以恢复快照（下一轮再用）
            LOGW("fallback full re-encode for question %s", q.id.c_str());
        }

        if (logits.empty()) {
            LOGE("suffix decode failed for question %s", q.id.c_str());
            continue;
        }

        evaluated_tokens += (int)suffix_toks.size();

        // 提取候选标签的 logp
        int n_opts = (int)q.option_labels.size();
        std::vector<float> cand_logps(n_opts);
        for (int i = 0; i < n_opts && i < (int)m->label_ids.size(); i++) {
            llama_token tid = m->label_ids[i];
            if (tid >= 0 && tid < (int)logits.size()) {
                cand_logps[i] = logits[tid];
            } else {
                cand_logps[i] = -100.0f;
            }
        }

        // softmax + 温度
        std::vector<float> probs = candidate_softmax(cand_logps, m->temperature);

        // 构建答案
        json answer;
        answer["type"] = q.type;

        json prob_map = json::object();
        float best_p = 0;
        std::string best_key;
        for (size_t i = 0; i < q.option_keys.size() && i < probs.size(); i++) {
            prob_map[q.option_keys[i]] = (double)probs[i];
            if (probs[i] > best_p) {
                best_p = probs[i];
                best_key = q.option_keys[i];
            }
        }
        answer["probabilities"] = prob_map;
        answer["confidence"] = (double)concentration(probs);

        if (q.type == "choice") {
            answer["choice"] = best_key;
            answer["margin"] = (double)top_margin(probs);
        } else if (q.type == "noul") {
            double yes_p = prob_map.value("yes", 0.0);
            answer["noul"] = yes_p;
        } else if (q.type == "score") {
            answer["level"] = best_key;
            answer["margin"] = (double)top_margin(probs);
            // expected value (numeric keys only)
            bool all_numeric = true;
            for (const auto& k : q.option_keys) {
                for (char c : k) {
                    if (!isdigit(c)) { all_numeric = false; break; }
                }
                if (!all_numeric) break;
            }
            if (all_numeric) {
                double expected = 0;
                for (size_t i = 0; i < q.option_keys.size() && i < probs.size(); i++) {
                    expected += std::stod(q.option_keys[i]) * probs[i];
                }
                answer["expected"] = expected;
            }
        }

        answer["entropy"] = (double)norm_entropy(probs);
        answers_json[q.id] = answer;

        auto t_q_end = std::chrono::high_resolution_clock::now();
        double ms = std::chrono::duration<double, std::milli>(t_q_end - t_q_start).count();
        per_field_ms.push_back(ms);
    }

    auto t_end = std::chrono::high_resolution_clock::now();
    double total_ms = std::chrono::duration<double, std::milli>(t_end - t_start).count();

    // 组装结果
    json result;
    result["model"] = m->model_name;
    result["answers"] = answers_json;

    json usage;
    usage["input_tokens"] = prefix_len;
    usage["evaluated_tokens"] = evaluated_tokens;
    usage["cached_tokens"] = cached_tokens;
    usage["output_tokens"] = 0;
    usage["decision_count"] = (int)questions.size();
    result["usage"] = usage;

    json timing;
    timing["total_ms"] = total_ms;
    timing["per_field_ms"] = per_field_ms;
    result["timing"] = timing;

    if (std::abs(m->temperature - 1.0f) > 1e-6f) {
        json calib;
        calib["method"] = "temperature-scaling";
        calib["temperature"] = (double)m->temperature;
        result["calibration"] = calib;
    } else {
        result["calibration"] = nullptr;
    }

    return str2jstring(env, result.dump());
}

// ---- 获取错误信息 ----
JNIEXPORT jstring JNICALL
Java_com_freeapi_proxy_gutsy_GutsyNative_nativeGetLastError(
    JNIEnv* env, jobject /*thiz*/) {
    if (!g_model) return str2jstring(env, "model not loaded");
    return str2jstring(env, g_model->last_error);
}

} // extern "C"

// ============================================================
// FastRPC / Hexagon NPU 探针
// ------------------------------------------------------------
// 目的：在真正引入 Hexagon SDK 之前，先回答一个决定性问题——
//   普通 App（untrusted_app 域）到底能不能访问 DSP 的 fastrpc 栈？
// 只做三件事（都不依赖 Hexagon SDK 头文件，常量按公开的 fastrpc 定义手写）：
//   1. dlopen("libcdsprpc.so")     —— 验证 linker namespace 是否放行
//   2. dlsym("remote_session_control") —— 验证导出符号
//   3. DSPRPC_CONTROL_UNSIGNED_MODULE(domain=CDSP, enable=1)
//      —— 验证能否开启 unsigned PD（这是加载未签名 skel 的前提）
// 返回值是 JSON，直接挂到 HTTP /v1/hexagon 上方便远程调用。
// ============================================================
#ifndef DSPRPC_CONTROL_UNSIGNED_MODULE
#define DSPRPC_CONTROL_UNSIGNED_MODULE 4   // 公开 fastrpc 定义
#endif
#ifndef GGML_HEXAGON_PROBE_CDSP_DOMAIN
#define GGML_HEXAGON_PROBE_CDSP_DOMAIN 3   // ADSP=1 MDSP=2 CDSP=3 SDSP=4
#endif

// Kotlin 侧在加载模型前调用：把 skel 所在目录写进环境变量，供 fastrpc 搜索
extern "C" JNIEXPORT void JNICALL
Java_com_freeapi_proxy_gutsy_GutsyNative_nativeSetSkelDir(JNIEnv* env, jobject /*thiz*/, jstring dir) {
    const char* c = dir ? env->GetStringUTFChars(dir, nullptr) : nullptr;
    if (c) {
        setenv("GGML_HEXAGON_SKEL_DIR", c, 1);
        LOGI("GGML_HEXAGON_SKEL_DIR -> %s", c);
        env->ReleaseStringUTFChars(dir, c);
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_freeapi_proxy_gutsy_GutsyNative_nativeProbeFastrpc(JNIEnv* env, jobject /*thiz*/) {
    json out = json::object();

    // 依次尝试：裸名 / vendor 绝对路径（App 的 namespace 未必包含 /vendor/lib64）
    static const char* kCandidates[] = {
        "libcdsprpc.so",
        "/vendor/lib64/libcdsprpc.so",
        "/system/lib64/libcdsprpc.so",
    };
    void* h = nullptr;
    json attempts = json::array();
    for (const char* p : kCandidates) {
        void* t = dlopen(p, RTLD_NOW);
        const char* e = t ? nullptr : dlerror();
        attempts.push_back({{"path", p}, {"ok", t != nullptr},
                            {"err", e ? std::string(e) : std::string()}});
        if (t) { h = t; break; }
    }
    out["attempts"] = attempts;
    if (!h) {
        out["dlopen"] = "fail";
        return str2jstring(env, out.dump());
    }
    out["dlopen"] = "ok";

    using rsc_t = int (*)(uint32_t, void*, uint32_t);
    rsc_t rsc = reinterpret_cast<rsc_t>(dlsym(h, "remote_session_control"));
    if (!rsc) {
        out["dlsym_remote_session_control"] = "missing";
        dlclose(h);
        return str2jstring(env, out.dump());
    }
    out["dlsym_remote_session_control"] = "ok";

    // 开启 unsigned PD：结构体 = { uint32 domain; uint32 enable; }
    struct { uint32_t domain; uint32_t enable; } unsigned_mod = {
        (uint32_t) GGML_HEXAGON_PROBE_CDSP_DOMAIN, 1u
    };
    int err = rsc(DSPRPC_CONTROL_UNSIGNED_MODULE, &unsigned_mod, sizeof(unsigned_mod));
    char hexbuf[32];
    snprintf(hexbuf, sizeof(hexbuf), "0x%x", (unsigned) err);
    out["unsigned_pd_err"] = err;
    out["unsigned_pd_err_hex"] = std::string(hexbuf);
    out["unsigned_pd_ok"] = (err == 0);

    dlclose(h);
    return str2jstring(env, out.dump());
}

// 诊断：返回当前进程 maps 里 ggml / c++ / gutsy 相关行（验证加载的是哪份 so）
extern "C" JNIEXPORT jstring JNICALL
Java_com_freeapi_proxy_gutsy_GutsyNative_nativeDumpSoMaps(JNIEnv* env, jobject /*thiz*/) {
    json out = json::object();
    FILE* f = fopen("/proc/self/maps", "r");
    if (!f) {
        out["error"] = "cannot open maps";
        return str2jstring(env, out.dump());
    }
    char line[512];
    json hits = json::array();
    while (fgets(line, sizeof(line), f)) {
        std::string s(line);
        if (s.find("ggml") != std::string::npos ||
            s.find("gutsy") != std::string::npos ||
            s.find("cdsprpc") != std::string::npos ||
            s.find("c++_shared") != std::string::npos) {
            if (hits.size() < 80) hits.push_back(s);
        }
    }
    fclose(f);
    out["maps"] = hits;
    return str2jstring(env, out.dump());
}
