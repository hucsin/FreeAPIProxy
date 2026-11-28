package com.freeapi.proxy.ui

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.freeapi.proxy.R
import com.freeapi.proxy.gutsy.GUTSY_SERVICE_PORT
import com.freeapi.proxy.gutsy.GutsyInferenceEngine
import com.freeapi.proxy.gutsy.GutsyModelManager
import com.freeapi.proxy.gutsy.GutsyModelVariant
import com.freeapi.proxy.gutsy.GutsyServiceRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Gutsy 决策服务页
 *
 * 功能：
 * 1. 下载/切换决策模型（q8_0 / q4_k_m）
 * 2. 启动/停止决策服务（7543端口）
 * 3. 配置 ZeroTier 网络访问（默认加入 cf719fd5405537b3）
 * 4. 显示服务状态、请求统计
 *
 * 接口格式：jev system_one（/v1/systemone），与 gutsy-inference / gutsy_agent.py 逐字同构。
 */
class GutsyFragment : Fragment(), Tile {

    private var rootView: LinearLayout? = null

    // UI 组件引用
    private var tvStatus: TextView? = null
    private var dotStatus: View? = null
    private var btnToggle: Button? = null
    private var tvModel: TextView? = null
    private var tvPort: TextView? = null
    private var tvConnections: TextView? = null
    private var tvRequests: TextView? = null
    private var tvPending: TextView? = null
    private var tvEntries: TextView? = null

    private var spModel: Spinner? = null
    private var btnDownload: Button? = null
    private var progressDownload: ProgressBar? = null
    private var tvDownloadStatus: TextView? = null

    private var swApiKeyRequired: Switch? = null
    private var etApiKey: android.widget.EditText? = null
    private var btnSaveApiKey: Button? = null
    private var tvApiKeyStatus: TextView? = null

    /**
     * 已把持久化的 API Key 回填进输入框。
     *
     * 为什么要有这个标记：MainActivity 每秒 ticker 刷新一次当前页，
     * 以前 refresh() 的写法是「输入框为空就回填已保存的 key」——
     * 用户手动清空输入框准备重输时，下一次刷新（≤1s）就把旧值又写回去，
     * 表现就是「清不掉、打字看不见效果」。回填只做一次即可。
     */
    private var apiKeyPrefilled = false

    private var downloadJob: Job? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val ctx = requireContext()
        return buildUi(ctx).also { rootView = it }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val ctx = requireContext()

        // 初始化 Gutsy 运行时
        GutsyServiceRuntime.prepare(ctx)

        // 绑定下载状态
        observeDownloadState()

        refresh()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        rootView = null
    }

    // ---- UI 构建 ----

    private fun buildUi(ctx: Context): LinearLayout {
        val dp = ctx.resources.displayMetrics.density
        fun dp2px(dpValue: Int) = (dpValue * dp + 0.5f).toInt()

        val root = LinearLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F5F7FA"))
            setPadding(dp2px(14), dp2px(14), dp2px(14), dp2px(14))
        }

        val scrollContent = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        // ===== 服务状态卡片 =====
        scrollContent.addView(buildSectionTitle(ctx, "决策服务"))
        scrollContent.addView(buildCard(ctx) { card ->
            // 状态行
            card.addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )

                dotStatus = View(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(dp2px(12), dp2px(12))
                    setBackgroundColor(Color.parseColor("#999999"))
                }.also { addView(it) }

                tvStatus = TextView(ctx).apply {
                    text = "未启动"
                    textSize = 16f
                    setTextColor(Color.parseColor("#1A1A2E"))
                    setPadding(dp2px(8), 0, 0, 0)
                    paint.isFakeBoldText = true
                }.also { addView(it) }

                addView(View(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                })

                btnToggle = Button(ctx).apply {
                    text = "启动服务"
                    setOnClickListener { onToggleService() }
                }.also { addView(it) }
            })

            // 分隔线
            card.addView(buildDivider(ctx, dp2px(12)))

            // 模型
            card.addView(buildStatRow(ctx, "当前模型", "—").also {
                tvModel = it.second
            }.first)
            card.addView(buildStatRow(ctx, "监听端口", "$GUTSY_SERVICE_PORT").also {
                tvPort = it.second
            }.first)
            card.addView(buildStatRow(ctx, "活跃连接", "0").also {
                tvConnections = it.second
            }.first)
            card.addView(buildStatRow(ctx, "累计请求", "0").also {
                tvRequests = it.second
            }.first)
            card.addView(buildStatRow(ctx, "排队中", "0").also {
                tvPending = it.second
            }.first)
            // 入口健康度：accept 线程死了 = 能连上但永远不响应，必须让它可见
            card.addView(buildStatRow(ctx, "监听入口", "—").also {
                tvEntries = it.second
            }.first)
        })

        // ===== 模型管理卡片 =====
        scrollContent.addView(buildSectionTitle(ctx, "模型管理"))
        scrollContent.addView(buildCard(ctx) { card ->
            // 模型选择
            card.addView(TextView(ctx).apply {
                text = "选择模型"
                textSize = 14f
                setTextColor(Color.parseColor("#666666"))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            })

            spModel = Spinner(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).also { it.topMargin = dp2px(6) }

                val variants = GutsyModelVariant.values()
                val labels = variants.map { "${it.displayName} — ${it.description}" }
                adapter = ArrayAdapter(
                    ctx, android.R.layout.simple_spinner_item, labels
                ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }

                onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(
                        parent: android.widget.AdapterView<*>?,
                        view: View?,
                        position: Int,
                        id: Long
                    ) {
                        val ctx = context?.applicationContext ?: return
                        val variant = GutsyModelVariant.values()[position.coerceIn(
                            0, GutsyModelVariant.values().size - 1
                        )]
                        // 只有当选择真的变化了才保存，避免程序化设置和用户选择互相覆盖
                        val current = GutsyModelManager.getSelectedModel(ctx)
                        if (current != variant) {
                            GutsyModelManager.setSelectedModel(ctx, variant)
                        }
                    }

                    override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
                }
            }.also { card.addView(it) }

            // 下载按钮
            btnDownload = Button(ctx).apply {
                text = "下载模型"
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).also { it.topMargin = dp2px(10) }
                setOnClickListener { onDownloadClick() }
            }.also { card.addView(it) }

            // 下载进度
            progressDownload = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).also { it.topMargin = dp2px(8) }
                max = 100
                progress = 0
            }.also { card.addView(it) }

            tvDownloadStatus = TextView(ctx).apply {
                text = "未下载"
                textSize = 12f
                setTextColor(Color.parseColor("#999999"))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).also { it.topMargin = dp2px(4) }
            }.also { card.addView(it) }
        })


        // ===== API Key 鉴权卡片 =====
        scrollContent.addView(buildSectionTitle(ctx, "API Key 鉴权"))
        scrollContent.addView(buildCard(ctx) { card ->
            // 启用开关
            card.addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )

                TextView(ctx).apply {
                    text = "启用 API Key 校验"
                    textSize = 14f
                    setTextColor(Color.parseColor("#1A1A2E"))
                    layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                    )
                }.also { addView(it) }

                swApiKeyRequired = Switch(ctx).apply {
                    setOnCheckedChangeListener { _, checked ->
                        context?.let { GutsyModelManager.setApiKeyRequired(it, checked) }
                    }
                }.also { addView(it) }
            })

            card.addView(buildDivider(ctx, dp2px(10)))

            // API Key 输入
            card.addView(TextView(ctx).apply {
                text = "API Key"
                textSize = 13f
                setTextColor(Color.parseColor("#888888"))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            })

            etApiKey = android.widget.EditText(ctx).apply {
                hint = "请输入 API Key"
                textSize = 14f
                setTextColor(Color.parseColor("#1A1A2E"))
                setHintTextColor(Color.parseColor("#999999"))
                // 带边框的输入框：默认下划线样式在白色卡片上几乎看不出来，
                // 用户会以为“点不进去”。给个明确的可输入区域。
                background = ContextCompat.getDrawable(ctx, R.drawable.bg_input)
                setPadding(dp2px(10), dp2px(8), dp2px(10), dp2px(8))
                minimumHeight = dp2px(44)
                setSingleLine()
                // 关闭自动纠错/联想：API Key 是密钥串，联想改写会直接毁掉它
                inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                    android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                imeOptions = EditorInfo.IME_ACTION_DONE
                setOnEditorActionListener { _, actionId, _ ->
                    if (actionId == EditorInfo.IME_ACTION_DONE) {
                        onSaveApiKey()
                        false
                    } else false
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).also { it.topMargin = dp2px(4) }
            }.also { card.addView(it) }

            // 保存按钮
            btnSaveApiKey = Button(ctx).apply {
                text = "保存 API Key"
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).also { it.topMargin = dp2px(10) }
                setOnClickListener { onSaveApiKey() }
            }.also { card.addView(it) }

            tvApiKeyStatus = TextView(ctx).apply {
                text = ""
                textSize = 12f
                setTextColor(Color.parseColor("#4CAF50"))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).also { it.topMargin = dp2px(4) }
            }.also { card.addView(it) }
        })
        // ===== 接口说明卡片 =====
        scrollContent.addView(buildSectionTitle(ctx, "接口说明"))
        scrollContent.addView(buildCard(ctx) { card ->
            card.addView(TextView(ctx).apply {
                text = "POST /v1/systemone"
                textSize = 14f
                setTextColor(Color.parseColor("#1A1A2E"))
                paint.isFakeBoldText = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            })

            card.addView(TextView(ctx).apply {
                text = "请求体: { state: ..., questions: { id: { type, instructions, criteria } } }"
                textSize = 12f
                setTextColor(Color.parseColor("#666666"))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).also { it.topMargin = dp2px(4) }
            })

            card.addView(TextView(ctx).apply {
                text = "格式与 jev system_one / gutsy-inference 逐字同构。"
                textSize = 12f
                setTextColor(Color.parseColor("#999999"))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).also { it.topMargin = dp2px(6) }
            })
        })

        // 必须套一层 ScrollView：本页内容（状态卡 + 模型卡 + API Key 卡 + 接口说明）
        // 高度远超一屏，直接塞进 MATCH_PARENT 的 LinearLayout 会被裁剪；
        // 更糟的是弹出软键盘时窗口按 adjustResize 变矮，位于屏幕底部的
        // 「API Key 输入框」会被顶到可视区之外 —— 表现为点了有焦点、键盘也在，
        // 但看不到光标和输入的字。ScrollView 会在聚焦时自动把输入框滚进可视区。
        val scrollView = ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
            isFillViewport = true
            isVerticalScrollBarEnabled = true
            addView(scrollContent)
        }
        root.addView(scrollView)
        return root
    }

    private fun buildSectionTitle(ctx: Context, title: String): TextView {
        val dp = ctx.resources.displayMetrics.density
        return TextView(ctx).apply {
            text = title
            textSize = 13f
            setTextColor(Color.parseColor("#888888"))
            setPadding(0, (4 * dp + 0.5f).toInt(), 0, (8 * dp + 0.5f).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
    }

    private inline fun buildCard(ctx: Context, block: (LinearLayout) -> Unit): LinearLayout {
        val dp = ctx.resources.displayMetrics.density
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((14 * dp + 0.5f).toInt(), (14 * dp + 0.5f).toInt(),
                (14 * dp + 0.5f).toInt(), (14 * dp + 0.5f).toInt())
            setBackgroundColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).also {
                it.bottomMargin = (12 * dp + 0.5f).toInt()
            }
            // 圆角背景（简化：用白色 + 边框）
            background = ContextCompat.getDrawable(ctx, R.drawable.bg_card)
        }
        block(card)
        return card
    }

    private fun buildDivider(ctx: Context, topMargin: Int = 0): View {
        return View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                1
            ).also { it.topMargin = topMargin }
            setBackgroundColor(Color.parseColor("#EEEEEE"))
        }
    }

    /**
     * 构建一行统计信息，返回 (rowView, valueTextView)
     * 调用方负责把 rowView 添加到父容器。
     */
    private fun buildStatRow(ctx: Context, key: String, value: String): Pair<View, TextView> {
        val dp = ctx.resources.displayMetrics.density
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).also { it.topMargin = (6 * dp + 0.5f).toInt() }
        }

        val keyTv = TextView(ctx).apply {
            text = key
            textSize = 13f
            setTextColor(Color.parseColor("#888888"))
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        }

        val valueTv = TextView(ctx).apply {
            text = value
            textSize = 13f
            setTextColor(Color.parseColor("#1A1A2E"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            gravity = Gravity.END
        }

        row.addView(keyTv)
        row.addView(valueTv)
        return Pair(row, valueTv)
    }

    // ---- 交互 ----

    private fun onToggleService() {
        val ctx = context ?: return
        val state = GutsyServiceRuntime.state
        when (state) {
            is GutsyServiceRuntime.State.Running -> {
                GutsyServiceRuntime.stop()
                toast("服务已停止")
            }
            is GutsyServiceRuntime.State.Stopped,
            is GutsyServiceRuntime.State.Failed -> {
                GutsyServiceRuntime.start(ctx)
                toast("正在启动服务...")
            }
            else -> {
                toast("服务正在初始化中...")
            }
        }
        refresh()
    }

    private fun onDownloadClick() {
        val ctx = context ?: return
        val variant = getSelectedVariant()

        if (GutsyModelManager.isModelDownloaded(ctx, variant)) {
            toast("模型已下载")
            return
        }

        if (GutsyModelManager.downloadState.value.status ==
            GutsyModelManager.DownloadStatus.DOWNLOADING) {
            GutsyModelManager.cancelDownload()
            toast("已取消下载")
            return
        }

        GutsyModelManager.startDownload(ctx, variant)
        toast("开始下载 ${variant.displayName}")
    }

    private fun getSelectedVariant(): GutsyModelVariant {
        val position = spModel?.selectedItemPosition ?: 1
        return GutsyModelVariant.values()[position.coerceIn(0, GutsyModelVariant.values().size - 1)]
    }

    private fun observeDownloadState() {
        // 简单轮询模式：refresh 时读取状态
    }

    private fun onSaveApiKey() {
        val ctx = context ?: return
        val key = etApiKey?.text?.toString()?.trim().orEmpty()
        GutsyModelManager.setApiKey(ctx, key)
        apiKeyPrefilled = true
        // 收起软键盘，露出下面的状态文字（否则提示被键盘挡住，看起来“没反应”）
        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
        imm?.hideSoftInputFromWindow(etApiKey?.windowToken, 0)
        etApiKey?.clearFocus()
        tvApiKeyStatus?.text = if (key.isEmpty()) "已清除 API Key" else "API Key 已保存"
        tvApiKeyStatus?.setTextColor(Color.parseColor("#4CAF50"))
    }

    // ---- Tile 接口 ----

    override fun refresh() {
        val ctx = context ?: return

        // 同步 Spinner 到当前保存的模型（只有位置不一致时才设置，避免触发不必要的 onItemSelected）
        val selected = GutsyModelManager.getSelectedModel(ctx)
        val sp = spModel
        if (sp != null && sp.selectedItemPosition != selected.ordinal &&
            sp.selectedItemPosition >= 0) {
            sp.setSelection(selected.ordinal)
        }

        // 更新下载状态
        val dlState = GutsyModelManager.downloadState.value
        progressDownload?.progress = dlState.progress
        tvDownloadStatus?.text = when (dlState.status) {
            GutsyModelManager.DownloadStatus.DOWNLOADING ->
                "下载中 ${dlState.progress}% · ${String.format("%.1f", dlState.speedMBps)} MB/s"
            GutsyModelManager.DownloadStatus.COMPLETED -> "下载完成 ✓"
            GutsyModelManager.DownloadStatus.FAILED -> "下载失败: ${dlState.error ?: "未知错误"}"
            GutsyModelManager.DownloadStatus.CANCELLED -> "已取消"
            GutsyModelManager.DownloadStatus.PENDING -> {
                if (GutsyModelManager.isModelDownloaded(ctx, getSelectedVariant()))
                    "已下载 ✓"
                else
                    "未下载（点击按钮下载）"
            }
        }
        btnDownload?.text = when (dlState.status) {
            GutsyModelManager.DownloadStatus.DOWNLOADING -> "取消下载"
            else -> "下载模型"
        }

        // 更新服务状态
        when (val state = GutsyServiceRuntime.state) {
            is GutsyServiceRuntime.State.Running -> {
                dotStatus?.setBackgroundColor(Color.parseColor("#4CAF50"))
                tvStatus?.text = "运行中"
                btnToggle?.text = "停止服务"
                tvModel?.text = state.modelName
                tvConnections?.text = state.activeConnections.toString()
                tvRequests?.text = state.totalRequests.toString()
                tvPending?.text = state.pendingInference.toString()
                // 入口健康度：stopped 意味着「端口能连上但永远没响应」，红色标出来
                val entries = state.entryStatus
                if (entries.isEmpty()) {
                    tvEntries?.text = "—"
                    tvEntries?.setTextColor(Color.parseColor("#1A1A2E"))
                } else {
                    tvEntries?.text = entries.entries.joinToString("  ") { (label, st) ->
                        "$label ${if (st == "accepting") "✓" else "✗停止"}"
                    }
                    val anyDead = entries.values.any { it != "accepting" }
                    tvEntries?.setTextColor(
                        Color.parseColor(if (anyDead) "#F44336" else "#4CAF50")
                    )
                }
            }
            is GutsyServiceRuntime.State.Starting,
            is GutsyServiceRuntime.State.Loading -> {
                dotStatus?.setBackgroundColor(Color.parseColor("#FFC107"))
                tvStatus?.text = if (state is GutsyServiceRuntime.State.Loading)
                    "加载模型中..." else "启动中..."
                btnToggle?.text = "启动中..."
                btnToggle?.isEnabled = false
            }
            is GutsyServiceRuntime.State.Failed -> {
                dotStatus?.setBackgroundColor(Color.parseColor("#F44336"))
                tvStatus?.text = "启动失败"
                btnToggle?.text = "重新启动"
                btnToggle?.isEnabled = true
            }
            is GutsyServiceRuntime.State.Stopped -> {
                dotStatus?.setBackgroundColor(Color.parseColor("#999999"))
                tvStatus?.text = "未启动"
                btnToggle?.text = "启动服务"
                btnToggle?.isEnabled = true
                tvModel?.text = "—"
                tvConnections?.text = "0"
                tvRequests?.text = "0"
                tvPending?.text = "0"
                tvEntries?.text = "—"
                tvEntries?.setTextColor(Color.parseColor("#1A1A2E"))
            }
            is GutsyServiceRuntime.State.Unavailable -> {
                dotStatus?.setBackgroundColor(Color.parseColor("#999999"))
                tvStatus?.text = "Native 不可用"
                btnToggle?.text = "不可用"
                btnToggle?.isEnabled = false
            }
        }

        // 更新 API Key 相关 UI
        swApiKeyRequired?.let { sw ->
            val required = GutsyModelManager.isApiKeyRequired(ctx)
            // 手指正按在开关上时不要去改它，否则会出现「点了有动画、松手又弹回去」
            if (!sw.isPressed && sw.isChecked != required) {
                sw.isChecked = required
            }
        }
        // 只在首次绑定回填一次；后续每秒刷新绝不能覆盖用户正在编辑的内容
        if (!apiKeyPrefilled) {
            apiKeyPrefilled = true
            if (etApiKey?.text.isNullOrEmpty()) {
                val currentKey = GutsyModelManager.getApiKey(ctx)
                if (currentKey.isNotEmpty()) {
                    etApiKey?.setText(currentKey)
                }
            }
        }
    }

    private fun toast(msg: String) {
        context?.let { Toast.makeText(it, msg, Toast.LENGTH_SHORT).show() }
    }
}
