package io.legado.app.help.plugin

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.annotations.SerializedName
import com.script.buildScriptBindings
import com.script.rhino.RhinoScriptEngine
import io.legado.app.constant.AppLog
import io.legado.app.data.entities.SearchBook
import io.legado.app.model.jsSource.JsSourceEngine
import io.legado.app.utils.GSON
import splitties.init.appCtx
import java.io.File

/**
 * 轻量插件系统。
 *
 * 插件是存放在应用私有目录 files/plugins/<id>.json 的 JSON 文件，例如：
 * {
 *   "id": "search_keyword_filter",
 *   "name": "搜索关键词屏蔽",
 *   "version": "1.1.0",
 *   "author": "内置",
 *   "description": "搜索结果中过滤掉书名/简介含屏蔽词的条目",
 *   "enabled": true,
 *   "config": "{\"keywords\":[{\"word\":\"关键词\",\"name\":true,\"intro\":true}]}",
 *   "settings": "{\"fields\":[{\"type\":\"keywordList\",\"key\":\"keywords\", ...}]}",
 *   "code": "function onSearchResult(books, keyword, config) { return books; }"
 * }
 *
 * 设计原则：**插件的 JS / config / settings 都是数据**，App 只提供通用运行时与通用设置渲染。
 * - 内置插件只在文件不存在时从 assets/plugins/<id>.json 播种一次，之后永不覆盖；
 * - 更新插件 = 用 /savePlugin 推一份新 JSON，或 App 内「导入插件」粘贴 JSON，不需要重装 APK；
 * - settings 是插件自己声明的表单描述（字段类型：keywordList / text / bool），
 *   App 按它渲染设置界面（见 PluginManageFragment），因此新增/修改插件选项也不需要改 App。
 *
 * 插件以 JS 编写，通过“钩子函数”介入应用流程。目前支持的钩子：
 *   onSearchResult(books, keyword, config) -> 过滤后的 books 数组
 *     books   : [{bookUrl, name, author, kind, intro, latestChapterTitle, wordCount, origin, originName, type}]
 *     keyword : 当前搜索词
 *     config  : 插件配置对象（JSON.parse(plugin.config)）
 *   返回 null 表示不修改；返回数组则使用返回的数组继续。
 */
object PluginManager {

    const val BUILTIN_SEARCH_FILTER_ID = "search_keyword_filter"

    private const val PLUGIN_DIR = "plugins"

    /** 内置插件只在插件文件不存在时从 assets 拷一份默认定义，此后永不覆盖 —— 插件更新走 /savePlugin 或导入（数据） */
    private const val SEED_ASSET_DIR = "plugins"

    private val pluginDir: File
        get() = File(appCtx.filesDir, PLUGIN_DIR).apply { if (!exists()) mkdirs() }

    data class PluginInfo(
        @SerializedName("id")
        var id: String = "",
        @SerializedName("name")
        var name: String = "",
        @SerializedName("version")
        var version: String = "1.0.0",
        @SerializedName("author")
        var author: String = "",
        @SerializedName("description")
        var description: String = "",
        @SerializedName("enabled")
        var enabled: Boolean = false,
        @SerializedName("config")
        var config: String = "{}",
        /** 插件自己声明的设置表单（JSON 字符串），App 按它通用渲染设置界面；空 = 用原始 JSON 编辑器 */
        @SerializedName("settings")
        var settings: String = "",
        @SerializedName("code")
        var code: String = ""
    )

    @Volatile
    private var cached: List<PluginInfo>? = null

    private fun pluginFile(id: String) = File(pluginDir, "$id.json")

    @Synchronized
    fun all(): List<PluginInfo> {
        cached?.let { return it }
        ensureBuiltin()
        val list = arrayListOf<PluginInfo>()
        pluginDir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") }?.forEach { f ->
            runCatching {
                val p = GSON.fromJson(f.readText(), PluginInfo::class.java)
                if (p != null && p.id.isNotBlank() && p.code.isNotBlank()) {
                    list.add(p)
                }
            }.onFailure { AppLog.put("读取插件失败: ${f.name}", it) }
        }
        list.sortBy { it.name }
        cached = list
        return list
    }

    @Synchronized
    fun reload() {
        cached = null
    }

    @Synchronized
    fun save(plugin: PluginInfo) {
        val id = plugin.id.trim()
        if (id.isEmpty() || !Regex("[A-Za-z0-9_\\-]+").matches(id)) {
            throw IllegalArgumentException("插件 id 只能包含字母、数字、下划线和横线")
        }
        plugin.id = id
        if (plugin.name.isBlank()) plugin.name = id
        if (plugin.version.isBlank()) plugin.version = "1.0.0"
        if (plugin.config.isBlank()) plugin.config = "{}"
        pluginFile(id).writeText(GSON.toJson(plugin))
        cached = null
    }

    @Synchronized
    fun setEnabled(id: String, enabled: Boolean) {
        val p = all().firstOrNull { it.id == id } ?: return
        p.enabled = enabled
        pluginFile(id).writeText(GSON.toJson(p))
        cached = null
    }

    @Synchronized
    fun delete(id: String) {
        if (id == BUILTIN_SEARCH_FILTER_ID) return
        pluginFile(id).delete()
        cached = null
    }

    fun builtin(): PluginInfo? = all().firstOrNull { it.id == BUILTIN_SEARCH_FILTER_ID }

    /**
     * 从粘贴的 JSON 字符串导入插件
     * @return first=是否成功 second=插件名或错误信息
     */
    @Synchronized
    fun importPlugin(text: String): Pair<Boolean, String> {
        return try {
            val p = GSON.fromJson(text.trim(), PluginInfo::class.java)
                ?: return false to "不是合法的 JSON 对象"
            if (p.id.isBlank()) return false to "缺少 id"
            if (!Regex("[A-Za-z0-9_\\-]+").matches(p.id)) {
                return false to "id 只能包含字母、数字、下划线和横线"
            }
            if (p.code.isBlank()) return false to "缺少 code"
            if (p.name.isBlank()) p.name = p.id
            if (p.version.isBlank()) p.version = "1.0.0"
            if (p.config.isBlank()) p.config = "{}"
            save(p)
            true to p.name
        } catch (e: Exception) {
            false to (e.message ?: "解析失败")
        }
    }

    // ───────────────────────── 配置读写（通用，不含任何具体插件的知识） ─────────────────────────

    /** 读取 config 为 JSON 对象（解析失败返回空对象） */
    fun configJson(plugin: PluginInfo): JsonObject {
        return try {
            JsonParser.parseString(plugin.config).takeIf { it.isJsonObject }?.asJsonObject
                ?: JsonObject()
        } catch (e: Exception) {
            JsonObject()
        }
    }

    /** 保存插件 config（只改 config 字段并落盘） */
    @Synchronized
    fun saveConfig(pluginId: String, config: String) {
        val p = all().firstOrNull { it.id == pluginId } ?: return
        p.config = config.ifBlank { "{}" }
        pluginFile(p.id).writeText(GSON.toJson(p))
        cached = null
    }

    // ───────────────────────── 钩子分发 ─────────────────────────

    /**
     * 搜索结果过滤钩子：对每个书源的返回结果调用插件的 onSearchResult
     */
    fun filterSearchBooks(keyword: String, books: List<SearchBook>): List<SearchBook> {
        if (books.isEmpty()) return books
        val plugins = all().filter { it.enabled && it.code.isNotBlank() }
        if (plugins.isEmpty()) return books
        var result = books
        for (p in plugins) {
            try {
                val outJson = runSearchHook(p, keyword, booksToJson(result))
                if (outJson != null) {
                    val keep = parseBookUrls(outJson)
                    result = result.filter { it.bookUrl in keep }
                }
            } catch (e: Throwable) {
                AppLog.put("插件[${p.name}]执行失败", e)
            }
            if (result.isEmpty()) break
        }
        return result
    }

    /**
     * 执行插件的 onSearchResult 钩子（供搜索过滤与 Web 调试接口共用）
     * @return 过滤后的 books JSON 数组字符串；null 表示插件未修改
     */
    fun runSearchHook(plugin: PluginInfo, keyword: String, booksJson: String): String? {
        val bindings = buildScriptBindings { b ->
            b["__booksJson"] = booksJson
            b["__keyword"] = keyword
            b["__configJson"] = plugin.config.ifBlank { "{}" }
        }
        val scope = RhinoScriptEngine.getRuntimeScope(bindings)
        val script = plugin.code + "\n" + HOOK_SNIPPET
        val raw = RhinoScriptEngine.eval(script, scope, null)
        val json = JsSourceEngine.normalizeJsResult(raw, null) ?: return null
        if (json.isBlank() || json == "null") return null
        val out = JsonParser.parseString(json)
        if (!out.isJsonArray) return null
        return json
    }

    fun booksToJson(books: List<SearchBook>): String {
        val arr = JsonArray()
        for (b in books) {
            val o = JsonObject()
            o.addProperty("bookUrl", b.bookUrl)
            o.addProperty("name", b.name)
            o.addProperty("author", b.author)
            o.addProperty("kind", b.kind ?: "")
            o.addProperty("intro", b.intro ?: "")
            o.addProperty("latestChapterTitle", b.latestChapterTitle ?: "")
            o.addProperty("wordCount", b.wordCount ?: "")
            o.addProperty("origin", b.origin)
            o.addProperty("originName", b.originName)
            o.addProperty("type", b.type)
            arr.add(o)
        }
        return GSON.toJson(arr)
    }

    private fun parseBookUrls(json: String): Set<String> {
        val keep = HashSet<String>()
        val out = JsonParser.parseString(json)
        if (out.isJsonArray) {
            out.asJsonArray.forEach { el ->
                if (el.isJsonObject) {
                    val u = el.asJsonObject.get("bookUrl")
                    if (u != null && !u.isJsonNull) keep.add(u.asString)
                }
            }
        }
        return keep
    }

    private const val HOOK_SNIPPET = """
;(function(){
  if (typeof onSearchResult !== "function") { return null; }
  var __books = JSON.parse(__booksJson);
  var __cfg = JSON.parse(__configJson || "{}");
  var __out = onSearchResult(__books, __keyword, __cfg);
  if (__out === null || __out === undefined) { return null; }
  return JSON.stringify(__out);
})()
"""

    // ───────────────────────── 内置插件（只做首次播种，不含任何业务逻辑） ─────────────────────────

    /**
     * 只在插件文件不存在时，把内置插件定义（assets/plugins/<id>.json）拷到 files/plugins/。
     * 已存在时**绝不覆盖**：插件的 JS、config、settings 都是数据，
     * 更新插件 = 用 /savePlugin 推送新的插件 JSON 或 App 内「导入插件」，不需要重装 APK。
     */
    private fun ensureBuiltin() {
        val f = pluginFile(BUILTIN_SEARCH_FILTER_ID)
        if (f.exists()) return
        runCatching {
            val json = appCtx.assets.open("$SEED_ASSET_DIR/$BUILTIN_SEARCH_FILTER_ID.json")
                .bufferedReader().use { it.readText() }
            f.writeText(json)
        }.onFailure { AppLog.put("写入内置插件默认定义失败", it) }
    }
}
