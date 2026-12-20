package io.legado.app.ui.main.my

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceViewHolder
import androidx.preference.SwitchPreferenceCompat
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.R
import io.legado.app.help.config.AppConfig
import io.legado.app.help.plugin.PluginManager
import io.legado.app.lib.dialogs.alert
import io.legado.app.lib.prefs.fragment.PreferenceFragment
import io.legado.app.lib.theme.accentColor
import io.legado.app.utils.GSON
import io.legado.app.utils.applyTint
import io.legado.app.utils.toastOnUi
import java.io.ByteArrayInputStream

/**
 * 插件管理页面（我的 → 插件）
 * 独立的二级设置页：
 *  - 已安装插件列表：点击条目（含开关）= 启用/停用；长按条目 = 进入该插件自己的设置
 *  - 导入插件 / 删除插件 放在右上角溢出菜单（⋮），与其它设置页操作风格一致
 *
 * 设置界面是**通用**的：完全由插件 JSON 里的 `settings` 描述驱动渲染，
 * 代码中不含任何针对具体插件的特判 —— 新增/修改插件选项只需改插件 JSON，不用改 App、不用重装 APK。
 * 支持字段类型：keywordList（单条输入 + 添加 + 每行若干勾选项 + 长按删除）、text（多行文本）、bool（开关）、
 * custom（插件自带 HTML 设置页，WebView 承载，window.LegadoPlugin 读写 config）。
 * 插件没写 settings 时回退为原始 config JSON 编辑器。
 */
class PluginManageFragment : PreferenceFragment() {

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.pref_plugin)
        rebuildPlugins()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        activity?.setTitle(R.string.plugin_manage)
    }

    override fun onResume() {
        super.onResume()
        // Web 接口可能改过插件，回到页面时刷新
        rebuildPlugins()
    }

    /** 按插件目录重建插件列表 */
    private fun rebuildPlugins() {
        val category = findPreference<PreferenceCategory>("pluginListCategory") ?: return
        category.isPersistent = false
        category.removeAll()
        val ctx = requireContext()
        val plugins = PluginManager.all()
        if (plugins.isEmpty()) {
            category.summary = "暂无插件"
            return
        }
        category.summary = null
        plugins.forEach { p ->
            val preference = PluginSwitchPreference(ctx).apply {
                key = "pluginEnabled_${p.id}"
                title = p.name
                summary = pluginSummary(p)
                isChecked = p.enabled
                isPersistent = false
                setOnPreferenceChangeListener { _, newValue ->
                    val enabled = newValue as Boolean
                    PluginManager.setEnabled(p.id, enabled)
                    ctx.toastOnUi(if (enabled) "已启用「${p.name}」" else "已停用「${p.name}」")
                    true
                }
                // 长按条目进入该插件自己的设置（点击/开关仍负责启用/停用）
                onConfigure = { openPluginSettings(p.id) }
            }
            category.addPreference(preference)
        }
    }

    private fun pluginSummary(p: PluginManager.PluginInfo): String {
        val base = buildString {
            if (p.description.isNotBlank()) {
                append(p.description)
                append('\n')
            }
            append("v").append(p.version)
            if (p.author.isNotBlank()) append(" · ").append(p.author)
        }
        // 摘要里的条目数也来自插件自己的 settings 描述（列表类字段）
        val listField = parseSchema(p.settings)?.fields?.firstOrNull { it.type == "keywordList" }
            ?: return base
        var count = 0
        forEachInArray(PluginManager.configJson(p), listField.key) { el ->
            when {
                el.isJsonPrimitive -> if (el.asString.trim().isNotEmpty()) count++
                el.isJsonObject -> count++
            }
        }
        return base + " · 已配置${listField.label ?: listField.key} $count 个"
    }

    /** 长按插件条目：进入该插件的设置（有 settings 描述 → 表单渲染；否则 → 原始 JSON 编辑） */
    private fun openPluginSettings(pluginId: String) {
        val plugin = PluginManager.all().firstOrNull { it.id == pluginId } ?: return
        val schema = parseSchema(plugin.settings)
        val customField = schema?.fields?.firstOrNull { it.type == "custom" && !it.html.isNullOrBlank() }
        if (customField != null) {
            showCustomSettings(plugin, customField)
        } else if (schema != null && schema.fields.isNotEmpty()) {
            showSchemaSettings(plugin, schema)
        } else {
            editPluginConfig(plugin)
        }
    }

    // ───────────────────────── 通用表单（由插件 JSON 的 settings 驱动） ─────────────────────────

    private class SettingsFlag(val key: String, val label: String, val defaultValue: Boolean)

    private class SettingsField(
        val type: String,
        val key: String,
        val label: String?,
        val hint: String?,
        val flags: List<SettingsFlag>,
        /** keywordList 输入方式："single"（默认，单条输入+添加按钮）/ "multiline"（多行文本，每行一个） */
        val inputMode: String = "single",
        /** keywordList 删除方式："longPress"（默认，长按条目删除）/ "none"（不提供长按删除） */
        val deleteGesture: String = "longPress",
        /** keywordList 长按删除时是否弹确认框（默认 true） */
        val confirmDelete: Boolean = true,
        /** type=custom 时：插件自带的设置页 HTML（内联，不允许外部资源/联网） */
        val html: String? = null
    )

    private class SettingsSchema(val title: String?, val fields: List<SettingsField>)

    /** 解析插件 JSON 里的 settings 描述（手工解析，避免 R8 影响反射） */
    private fun parseSchema(text: String): SettingsSchema? {
        if (text.isBlank()) return null
        return runCatching {
            val o = JsonParser.parseString(text).asJsonObject
            val fields = ArrayList<SettingsField>()
            o.optArray("fields")?.forEach { el ->
                if (!el.isJsonObject) return@forEach
                val fo = el.asJsonObject
                val type = fo.optString("type") ?: "text"
                val key = fo.optString("key") ?: if (type == "custom") "" else return@forEach
                val flags = ArrayList<SettingsFlag>()
                fo.optArray("flags")?.forEach { fe ->
                    if (!fe.isJsonObject) return@forEach
                    val fObj = fe.asJsonObject
                    val fk = fObj.optString("key") ?: return@forEach
                    flags.add(
                        SettingsFlag(
                            fk,
                            fObj.optString("label") ?: fk,
                            fObj.optBoolean("default") ?: true
                        )
                    )
                }
                fields.add(
                    SettingsField(
                        type,
                        key,
                        fo.optString("label"),
                        fo.optString("hint"),
                        flags,
                        fo.optString("input") ?: "single",
                        fo.optString("deleteGesture") ?: "longPress",
                        fo.optBoolean("confirmDelete") ?: true,
                        fo.optString("html")
                    )
                )
            }
            SettingsSchema(o.optString("title"), fields)
        }.getOrNull()
    }

    private fun showSchemaSettings(plugin: PluginManager.PluginInfo, schema: SettingsSchema) {
        val ctx = requireContext()
        val cfg = PluginManager.configJson(plugin)
        val density = resources.displayMetrics.density
        val pad16 = (16 * density).toInt()
        val pad8 = (8 * density).toInt()

        val content = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        // 点“确定”时依次执行：把各字段的 UI 值写回 cfg
        val appliers = ArrayList<() -> Unit>()

        schema.fields.forEachIndexed { index, field ->
            if (index > 0) {
                content.addView(View(ctx).apply { minimumHeight = pad8 })
            }
            when (field.type) {
                "keywordList" -> addKeywordListField(ctx, cfg, field, content, appliers, pad8)
                "bool" -> addBoolField(ctx, cfg, field, content, appliers, pad8)
                "text" -> addTextField(ctx, cfg, field, content, appliers, pad8)
                else -> Unit
            }
        }

        // 限高滚动：内容再多也不会把对话框的「确定 / 取消」按钮挤出屏幕
        val dm = resources.displayMetrics
        val maxScrollHeight = minOf(
            (dm.heightPixels * 0.55f).toInt(),
            (dm.heightPixels - (300 * dm.density).toInt())
        ).coerceAtLeast((120 * dm.density).toInt())
        val scroll = MaxHeightScrollView(ctx, maxScrollHeight).apply {
            setPadding(pad16, pad8, pad16, 0)
            addView(content)
        }
        val info = buildString {
            append("v").append(plugin.version)
            if (plugin.author.isNotBlank()) append(" · ").append(plugin.author)
            if (plugin.description.isNotBlank()) {
                append('\n')
                append(plugin.description)
            }
        }
        alert {
            setTitle("${plugin.name} · ${schema.title ?: "设置"}")
            setMessage(info)
            customView { scroll }
            okButton {
                appliers.forEach { it.invoke() }
                PluginManager.saveConfig(plugin.id, GSON.toJson(cfg))
                requireContext().toastOnUi("已保存「${plugin.name}」的设置")
                rebuildPlugins()
            }
            cancelButton()
        }
    }

    /**
     * custom 字段：设置页完全由插件 JSON 里的 html 决定（WebView 承载）。
     * 插件 HTML 里通过 window.LegadoPlugin 读写 config：
     *   LegadoPlugin.getConfig()   -> 当前 config 的 JSON 字符串
     *   LegadoPlugin.saveConfig(j) -> 校验并保存 config（保存成功后关闭设置页）
     *   LegadoPlugin.close()       -> 关闭设置页（不保存）
     *   LegadoPlugin.isNightTheme()-> 当前是否深色主题（供 HTML 调样式）
     * 安全：不允许联网（http/https 子资源请求一律拦截），HTML 请用内联样式与脚本。
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun showCustomSettings(plugin: PluginManager.PluginInfo, field: SettingsField) {
        val ctx = requireContext()
        val cfg = PluginManager.configJson(plugin)
        val dm = resources.displayMetrics
        val webHeight = (dm.heightPixels * 0.62f).toInt()

        val webView = WebView(ctx).apply {
            setBackgroundColor(Color.TRANSPARENT)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val url = request?.url?.toString().orEmpty()
                    // custom 设置页必须是纯内联 HTML：外部 http/https 请求一律拦截
                    if (url.startsWith("http://") || url.startsWith("https://")) {
                        return WebResourceResponse(
                            "text/plain", "utf-8", ByteArrayInputStream(ByteArray(0))
                        )
                    }
                    return null
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                webHeight
            )
        }
        var dialogRef: AlertDialog? = null
        val bridge = PluginSettingsBridge(
            getConfig = { GSON.toJson(cfg) },
            onSave = { json ->
                Handler(Looper.getMainLooper()).post {
                    val text = json.trim().ifEmpty { "{}" }
                    val isObj = runCatching {
                        JsonParser.parseString(text).isJsonObject
                    }.getOrDefault(false)
                    if (isObj) {
                        PluginManager.saveConfig(plugin.id, text)
                        requireContext().toastOnUi("已保存「${plugin.name}」的设置")
                        rebuildPlugins()
                        dialogRef?.dismiss()
                    } else {
                        requireContext().toastOnUi("配置不是合法 JSON 对象，未保存")
                    }
                }
            },
            onClose = { Handler(Looper.getMainLooper()).post { dialogRef?.dismiss() } },
            nightTheme = { AppConfig.isNightTheme }
        )
        webView.addJavascriptInterface(bridge, "LegadoPlugin")
        webView.loadDataWithBaseURL(
            "https://legado.plugin.local/",
            field.html.orEmpty(),
            "text/html",
            "utf-8",
            null
        )
        dialogRef = alert {
            setTitle("${plugin.name} · 设置")
            customView { webView }
            negativeButton("关闭")
            onDismiss { webView.destroy() }
        }
    }

    /**
     * keywordList 字段（行为由 schema 属性控制，插件 JSON 里可改，不用改 App）：
     *  - input = "single"（默认）：上方单条输入框 + 「添加」按钮，一次一个条目；
     *    点「添加」/键盘完成键立刻进列表，或直接点对话框「确定」时把输入框里那条一并加入
     *  - input = "multiline"：上方多行文本框，每行一个条目（随输入实时解析）
     *  - deleteGesture = "longPress"（默认）：长按某个条目行 → （confirmDelete=true 时先确认）删除
     *  - deleteGesture = "none"：不提供长按删除（multiline 下删除就是改文本框）
     *  - 每个条目行：条目文本 + 按 flags 生成的勾选框（默认值取 flag.default，缺省 true）
     */
    private fun addKeywordListField(
        ctx: Context,
        cfg: JsonObject,
        field: SettingsField,
        parent: LinearLayout,
        appliers: MutableList<() -> Unit>,
        pad: Int
    ) {
        // 条目 -> (flagKey -> checked)，LinkedHashMap 保持输入顺序
        val state = LinkedHashMap<String, MutableMap<String, Boolean>>()
        fun defaultFlags(): MutableMap<String, Boolean> =
            HashMap<String, Boolean>().also { m -> field.flags.forEach { f -> m[f.key] = f.defaultValue } }

        forEachInArray(cfg, field.key) { el ->
            when {
                el.isJsonPrimitive -> {
                    val w = el.asString.trim()
                    if (w.isNotEmpty() && w !in state) state[w] = defaultFlags()
                }
                el.isJsonObject -> {
                    val o = el.asJsonObject
                    val w = o.optString("word")?.trim().orEmpty()
                    if (w.isNotEmpty() && w !in state) {
                        state[w] = defaultFlags().also { m ->
                            field.flags.forEach { f -> o.optBoolean(f.key)?.let { m[f.key] = it } }
                        }
                    }
                }
            }
        }

        field.label?.let { label ->
            parent.addView(TextView(ctx).apply {
                text = label
                textSize = 15f
            })
        }
        field.hint?.let { hint ->
            parent.addView(TextView(ctx).apply {
                text = hint
                textSize = 12f
                setPadding(0, pad / 4, 0, 0)
            })
        }

        val rows = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        /** 重建条目行（两种输入模式各自赋值） */
        var rebuildRows: () -> Unit = {}

        /** 删除一个条目（按 schema 的 deleteGesture / confirmDelete 处理） */
        fun deleteWord(word: String) {
            if (field.deleteGesture == "none") return
            if (field.confirmDelete) {
                alert(
                    "删除「$word」",
                    "确定从${field.label ?: field.key}中删除「$word」？"
                ) {
                    okButton {
                        state.remove(word)
                        rebuildRows()
                    }
                    cancelButton()
                }
            } else {
                state.remove(word)
                rebuildRows()
            }
        }

        if (field.inputMode == "multiline") {
            // ── multiline：多行文本框，每行一个条目 ──
            val edit = createMultilineEdit(state.keys.joinToString("\n"), field.hint ?: "每行一个")
            edit.maxLines = 6
            parent.addView(
                edit,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = pad }
            )
            parent.addView(
                rows,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = pad }
            )
            fun parseWords(): List<String> = edit.text?.toString().orEmpty()
                .split("\n").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            rebuildRows = {
                rows.removeAllViews()
                val current = parseWords()
                state.keys.retainAll(current.toSet())
                current.forEach { word ->
                    val flagsOfWord = state.getOrPut(word) { defaultFlags() }
                    rows.addView(buildKeywordRow(ctx, word, field, flagsOfWord, pad, ::deleteWord))
                }
            }
            edit.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) = rebuildRows()
            })
            rebuildRows()
            appliers.add {
                // 以文本框内容为准（多行模式下 state 里被删掉的行已在 afterTextChanged 清掉）
                val arr = JsonArray()
                parseWords().forEach { word ->
                    val st = state[word] ?: defaultFlags()
                    val o = JsonObject()
                    o.addProperty("word", word)
                    field.flags.forEach { f -> o.addProperty(f.key, st[f.key] ?: f.defaultValue) }
                    arr.add(o)
                }
                cfg.remove("fields")
                cfg.add(field.key, arr)
            }
            return
        }

        // ── single（默认）：单条输入 + 「添加」按钮 ──
        val inputRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, pad, 0, 0)
        }
        val input = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_DONE
            hint = "输入一个条目"
            setSingleLine(true)
        }
        inputRow.addView(
            input,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        val addButton = Button(ctx).apply { text = "添加" }
        inputRow.addView(addButton)
        parent.addView(
            inputRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        parent.addView(
            rows,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = pad }
        )

        /** 把输入框文字（按换行拆分，兼容粘贴多行）并入 state，返回新增数量；输入框清空 */
        fun consumePendingInput(): Int {
            val raw = input.text?.toString().orEmpty()
            val parts = raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.isEmpty()) return 0
            var added = 0
            parts.forEach { w ->
                if (w !in state) {
                    state[w] = defaultFlags()
                    added++
                }
            }
            input.setText("")
            return added
        }

        rebuildRows = {
            rows.removeAllViews()
            if (state.isEmpty()) {
                rows.addView(TextView(ctx).apply {
                    text = "暂无条目（在上方输入后点「添加」）"
                    textSize = 12f
                })
            } else {
                state.forEach { (word, flagsOfWord) ->
                    rows.addView(buildKeywordRow(ctx, word, field, flagsOfWord, pad, ::deleteWord))
                }
            }
        }

        addButton.setOnClickListener {
            val raw = input.text?.toString().orEmpty().trim()
            val added = consumePendingInput()
            if (raw.isNotEmpty() && added == 0) ctx.toastOnUi("「$raw」已在列表中")
            rebuildRows()
        }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                val raw = input.text?.toString().orEmpty().trim()
                val added = consumePendingInput()
                if (raw.isNotEmpty() && added == 0) ctx.toastOnUi("「$raw」已在列表中")
                rebuildRows()
                true
            } else {
                false
            }
        }
        rebuildRows()

        appliers.add {
            // 对话框点「确定」= 输入框里还没点「添加」的条目也一并加入并保存
            consumePendingInput()
            val arr = JsonArray()
            state.forEach { (word, st) ->
                val o = JsonObject()
                o.addProperty("word", word)
                field.flags.forEach { f -> o.addProperty(f.key, st[f.key] ?: f.defaultValue) }
                arr.add(o)
            }
            cfg.remove("fields")
            cfg.add(field.key, arr)
        }
    }

    /** keywordList 的一个条目行：文本（占满剩余宽度）+ 若干勾选框；长按行 = 删除（deleteGesture=longPress 时） */
    private fun buildKeywordRow(
        ctx: Context,
        word: String,
        field: SettingsField,
        flagsOfWord: MutableMap<String, Boolean>,
        pad: Int,
        onLongPress: (String) -> Unit
    ): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, pad / 2, 0, pad / 2)
        }
        row.addView(TextView(ctx).apply {
            text = word
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        field.flags.forEach { flag ->
            row.addView(CheckBox(ctx).apply {
                text = flag.label
                isChecked = flagsOfWord[flag.key] ?: flag.defaultValue
                setOnCheckedChangeListener { _, checked -> flagsOfWord[flag.key] = checked }
            })
        }
        if (field.deleteGesture == "longPress") {
            row.setOnLongClickListener {
                onLongPress(word)
                true
            }
        }
        return row
    }

    private fun addBoolField(
        ctx: Context,
        cfg: JsonObject,
        field: SettingsField,
        parent: LinearLayout,
        appliers: MutableList<() -> Unit>,
        pad: Int
    ) {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, pad, 0, 0)
        }
        row.addView(TextView(ctx).apply {
            text = field.label ?: field.key
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val switch = SwitchCompat(ctx).apply {
            isChecked = cfg.optBoolean(field.key) ?: false
            if (!isInEditMode) applyTint(context.accentColor)
        }
        row.addView(switch)
        parent.addView(row)
        field.hint?.let { h ->
            parent.addView(TextView(ctx).apply {
                text = h
                textSize = 12f
            })
        }
        appliers.add { cfg.addProperty(field.key, switch.isChecked) }
    }

    private fun addTextField(
        ctx: Context,
        cfg: JsonObject,
        field: SettingsField,
        parent: LinearLayout,
        appliers: MutableList<() -> Unit>,
        pad: Int
    ) {
        field.label?.let { label ->
            parent.addView(TextView(ctx).apply {
                text = label
                textSize = 15f
                setPadding(0, pad, 0, 0)
            })
        }
        val current = cfg.get(field.key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        val edit = createMultilineEdit(current, field.hint ?: "")
        parent.addView(
            edit,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = pad }
        )
        appliers.add { cfg.addProperty(field.key, edit.text?.toString().orEmpty()) }
    }

    // ───────────────────────── 回退：无 settings 描述的插件直接编辑 config JSON ─────────────────────────

    private fun editPluginConfig(plugin: PluginManager.PluginInfo) {
        val edit = createMultilineEdit(plugin.config, "插件配置 JSON，如 {\"key\":\"value\"}")
        val info = buildString {
            append("v").append(plugin.version)
            if (plugin.author.isNotBlank()) append(" · ").append(plugin.author)
            if (plugin.description.isNotBlank()) {
                append('\n')
                append(plugin.description)
            }
        }
        alert {
            setTitle("${plugin.name} · 设置")
            setMessage(info)
            customView { wrapEdit(edit) }
            okButton {
                val newConfig = edit.text?.toString().orEmpty().trim()
                val checked = newConfig.ifEmpty { "{}" }
                if (runCatching { JsonParser.parseString(checked) }.isFailure) {
                    requireContext().toastOnUi("配置不是合法 JSON，未保存")
                    return@okButton
                }
                PluginManager.saveConfig(plugin.id, checked)
                requireContext().toastOnUi("已保存「${plugin.name}」的配置")
                rebuildPlugins()
            }
            cancelButton()
        }
    }

    /** 粘贴 JSON 导入插件（右上角菜单调用） */
    fun importPluginByPaste() {
        val edit = createMultilineEdit("", "粘贴插件 JSON")
        val sample = "{\"id\":\"my_plugin\",\"name\":\"我的插件\",\"version\":\"1.0.0\"," +
                "\"description\":\"说明\",\"enabled\":true,\"config\":\"{}\"," +
                "\"code\":\"function onSearchResult(books, keyword, config){ return books; }\"}"
        alert {
            setTitle("导入插件")
            setMessage("插件 JSON 格式：\n$sample")
            customView { wrapEdit(edit) }
            okButton {
                val (ok, msg) = PluginManager.importPlugin(edit.text?.toString().orEmpty())
                if (ok) {
                    requireContext().toastOnUi("导入成功：$msg")
                    rebuildPlugins()
                } else {
                    requireContext().toastOnUi("导入失败：$msg")
                }
            }
            cancelButton()
        }
    }

    /** 列出可删除的自定义插件（右上角菜单调用） */
    fun showDeletePluginList() {
        val plugins = PluginManager.all()
            .filter { it.id != PluginManager.BUILTIN_SEARCH_FILTER_ID }
        if (plugins.isEmpty()) {
            requireContext().toastOnUi("没有可删除的自定义插件（内置插件不可删除）")
            return
        }
        val names: List<CharSequence> = plugins.map { "${it.name} v${it.version}" }
        alert {
            setTitle("删除插件")
            items(names) { _, index ->
                val p = plugins.getOrNull(index) ?: return@items
                alert(
                    "删除插件",
                    "确定删除插件「${p.name}」？"
                ) {
                    okButton {
                        PluginManager.delete(p.id)
                        requireContext().toastOnUi("已删除")
                        rebuildPlugins()
                    }
                    cancelButton()
                }
            }
            negativeButton("取消")
        }
    }

    // ───────────────────────── 小工具 ─────────────────────────

    private fun createMultilineEdit(text: String, hintText: String): EditText {
        val edit = EditText(requireContext())
        edit.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        edit.minLines = 3
        edit.maxLines = 8
        edit.hint = hintText
        edit.setText(text)
        return edit
    }

    private fun wrapEdit(edit: EditText): FrameLayout {
        val container = FrameLayout(requireContext())
        val pad = (16 * resources.displayMetrics.density).toInt()
        container.setPadding(pad, pad, pad, 0)
        container.addView(
            edit,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        return container
    }
}

/** 便于从 JsonObject 里安全读取数组/字符串/布尔（字段缺失或类型不对返回 null） */
private fun JsonObject.optArray(key: String): JsonArray? =
    runCatching { getAsJsonArray(key) }.getOrNull()

private fun JsonObject.optString(key: String): String? =
    runCatching { get(key)?.takeIf { it.isJsonPrimitive }?.asString }.getOrNull()

private fun JsonObject.optBoolean(key: String): Boolean? =
    runCatching { get(key)?.takeIf { it.isJsonPrimitive }?.asBoolean }.getOrNull()

/** cfg[key] 数组的元素遍历（不存在或不是数组直接跳过） */
private inline fun forEachInArray(
    cfg: JsonObject,
    key: String,
    action: (com.google.gson.JsonElement) -> Unit
) {
    val arr = cfg.optArray(key) ?: return
    arr.forEach(action)
}

/**
 * 限高滚动容器：把内容高度封顶在 maxHeight 内（内容更短时仍按内容收缩），
 * 避免表单项很多时把对话框下方的「确定 / 取消」按钮挤出屏幕。
 */
private class MaxHeightScrollView(context: Context, private val maxHeight: Int) : ScrollView(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val capped = android.view.View.MeasureSpec.makeMeasureSpec(
            maxHeight,
            android.view.View.MeasureSpec.AT_MOST
        )
        super.onMeasure(widthMeasureSpec, capped)
    }
}

/** 供 custom(WebView) 设置页使用的 JS 桥：网页里 window.LegadoPlugin.xxx() */
class PluginSettingsBridge(
    private val getConfig: () -> String,
    private val onSave: (String) -> Unit,
    private val onClose: () -> Unit,
    private val nightTheme: () -> Boolean
) {
    @JavascriptInterface
    fun getConfig(): String = getConfig.invoke()

    @JavascriptInterface
    fun saveConfig(json: String) = onSave.invoke(json)

    @JavascriptInterface
    fun close() = onClose.invoke()

    @JavascriptInterface
    fun isNightTheme(): Boolean = nightTheme.invoke()
}

/**
 * 插件条目：点击条目（含右侧开关）= 启用/停用；长按条目 = 进入该插件的设置。
 *
 * 注意：androidx 的开关布局 preference_widget_switch_compat.xml 里 SwitchCompat 是
 * clickable=false 的，开关的点击会冒泡到整行，由 androidx 装在 itemView 上的
 * mClickListener 调 performClick() 完成切换（应用里所有 SwitchPreference 都是这个机制）。
 * 所以这里**绝对不能**覆盖 itemView 的点击监听器，否则开关就点不动了；
 * 需要“进入插件设置”的入口只能挂在长按上。
 *
 * 复用应用自定义偏好布局的开关项（项目内置 SwitchPreference 需要 AttributeSet，无法代码构造）
 */
private class PluginSwitchPreference(context: Context) : SwitchPreferenceCompat(context) {

    /** 长按条目时回调，用于打开该插件的设置 */
    var onConfigure: (() -> Unit)? = null

    init {
        layoutResource = R.layout.view_preference
        isPersistent = false
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        val switchView = io.legado.app.lib.prefs.Preference.bindView<SwitchCompat>(
            context, holder, icon, title, summary,
            widgetLayoutResource, androidx.preference.R.id.switchWidget
        )
        if (switchView is SwitchCompat && !switchView.isInEditMode) {
            switchView.applyTint(context.accentColor)
        }
        super.onBindViewHolder(holder)
        // super 已把 itemView 的 click 设为 androidx 的切换逻辑，保持不动；
        // 长按另挂：打开该插件的设置
        holder.itemView.setOnLongClickListener {
            onConfigure?.invoke()
            true
        }
    }
}
