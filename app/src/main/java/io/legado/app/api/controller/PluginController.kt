package io.legado.app.api.controller

import com.google.gson.JsonParser
import io.legado.app.api.ReturnData
import io.legado.app.help.plugin.PluginManager
import io.legado.app.utils.GSON

/**
 * 插件 Web 接口（App 内置 Web 服务，默认端口 1122）：
 *   GET  /getPlugins     -> 插件列表
 *   POST /savePlugin     -> body: 插件 JSON（新增或覆盖保存；enabled 一并生效）
 *   POST /deletePlugin   -> body: {"id":"插件id"}  （内置插件不可删）
 *   POST /testPlugin     -> body: {"id":"search_keyword_filter","keyword":"穿越","books":[{...}]}
 *                           调试 onSearchResult 钩子：不传 plugin 时按 id 取已保存插件，
 *                           books 不传则用内置示例数据。返回过滤后的书籍数组 JSON。
 */
object PluginController {

    private const val DEFAULT_TEST_BOOKS =
        """[{"bookUrl":"https://example.com/1","name":"测试书籍·关键词","author":"作者A","kind":"玄幻","intro":"简介"},{"bookUrl":"https://example.com/2","name":"正常书名","author":"作者B","kind":"都市","intro":"正常简介"}]"""

    val plugins: ReturnData
        get() = ReturnData().setData(PluginManager.all())

    fun savePlugin(postData: String?): ReturnData {
        val returnData = ReturnData()
        postData ?: return returnData.setErrorMsg("数据不能为空")
        val (ok, msg) = PluginManager.importPlugin(postData)
        return if (ok) returnData.setData(msg) else returnData.setErrorMsg(msg)
    }

    fun deletePlugin(postData: String?): ReturnData {
        val returnData = ReturnData()
        postData ?: return returnData.setErrorMsg("数据不能为空")
        val obj = runCatching { JsonParser.parseString(postData).asJsonObject }.getOrNull()
            ?: return returnData.setErrorMsg("格式不对，需要 {\"id\":\"插件id\"}")
        val id = obj.get("id")?.takeIf { it.isJsonPrimitive }?.asString
            ?: return returnData.setErrorMsg("缺少 id")
        if (id == PluginManager.BUILTIN_SEARCH_FILTER_ID) {
            return returnData.setErrorMsg("内置插件不可删除，可以改为禁用")
        }
        PluginManager.delete(id)
        return returnData.setData("已删除")
    }

    fun testPlugin(postData: String?): ReturnData {
        val returnData = ReturnData()
        postData ?: return returnData.setErrorMsg("数据不能为空")
        val obj = runCatching { JsonParser.parseString(postData).asJsonObject }.getOrNull()
            ?: return returnData.setErrorMsg("格式不对")
        val pluginEl = obj.get("plugin")
        val plugin = if (pluginEl != null && pluginEl.isJsonObject) {
            GSON.fromJson(GSON.toJson(pluginEl), PluginManager.PluginInfo::class.java)
        } else {
            val id = obj.get("id")?.takeIf { it.isJsonPrimitive }?.asString
                ?: PluginManager.BUILTIN_SEARCH_FILTER_ID
            PluginManager.all().firstOrNull { it.id == id }
        }
        if (plugin == null) return returnData.setErrorMsg("找不到插件")
        val keyword = obj.get("keyword")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
        val booksJson = obj.get("books")?.let { GSON.toJson(it) } ?: DEFAULT_TEST_BOOKS
        return try {
            val out = PluginManager.runSearchHook(plugin, keyword, booksJson)
            returnData.setData(out ?: booksJson)
        } catch (e: Exception) {
            returnData.setErrorMsg(e.message ?: "插件执行失败")
        }
    }
}
