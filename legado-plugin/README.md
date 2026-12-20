# 开源阅读（Legado）插件系统 + 搜索关键词屏蔽

基于 `LegadoTeam/legado`（Android，Kotlin）源码的改动集合：给 App 加一套**轻量 JS 插件框架**，
并内置第一个插件「**搜索关键词屏蔽**」（过滤搜索结果里命中屏蔽词的书）。
同时把插件能力挂到 App 自带的 Web 服务（默认端口 1122）上，方便用 HTTP 直接调试。

**核心原则：插件的 JS / 配置 / 设置表单全部是数据（插件 JSON），不是代码。**
App 只提供通用运行时与通用设置渲染；内置插件只在插件文件不存在时从 assets 播种一次，之后**永不覆盖**。
更新插件 = `POST /savePlugin` 推一份新 JSON（或 App 内「导入插件」粘贴 JSON），**不需要重装 APK**。

> 补丁文件：`plugin-system.patch`（1638 行 / 18 个文件（含 6 个新增），相对 `LegadoTeam/legado` master 的 unified diff，可直接 `git apply`）

---

## 一、改了什么

### 新增文件

| 文件 | 作用 |
|---|---|
| `app/src/main/java/io/legado/app/help/plugin/PluginManager.kt` | 插件管理器：加载/保存/启停/删除插件；通用 `configJson()` / `saveConfig()`；执行 JS 钩子；内置插件只从 assets 播种一次；`PluginInfo` 全字段带 `@SerializedName`（新增 `settings`） |
| `legado-plugin/plugins/`（仓库附件，不随 APK） | `search_keyword_filter_webui.html/.json`：custom(WebView) 设置页示例，推给手机即可把屏蔽词设置页换成 HTML 布局 |
| `app/src/main/java/io/legado/app/ui/main/my/PluginManageFragment.kt` | 设置页的「插件」**二级页面**（PreferenceFragment）：开关列表（点击启停、长按进设置）+ **按插件 JSON 的 `settings` schema 通用渲染设置表单**（`keywordList` / `text` / `bool`）；无 `settings` 时回退为原始 JSON 编辑 |
| `app/src/main/assets/plugins/search_keyword_filter.json` | **内置插件的默认定义**（id/name/version/config/settings/code 全套数据），只在 `files/plugins/search_keyword_filter.json` 不存在时播种一次 |
| `app/src/main/res/xml/pref_plugin.xml` | 插件二级页面的偏好布局（只有 `pluginListCategory`，插件条目运行时动态生成） |
| `app/src/main/res/menu/plugin_manage.xml` | 插件页右上角溢出菜单：导入插件 / 删除插件 |
| `app/src/main/java/io/legado/app/api/controller/PluginController.kt` | Web 接口：`/getPlugins` `/savePlugin` `/deletePlugin` `/testPlugin` |

### 修改的文件

| 文件 | 改动 |
|---|---|
| `model/webBook/SearchModel.kt` | 每个书源搜索返回后调用 `PluginManager.filterSearchBooks(key, items)` 再入库/合并（搜索主流程 + WebSocket 搜索都经过这里） |
| `web/HttpServer.kt` | 注册插件相关 HTTP 路由；`/savePlugin` `/deletePlugin` `/testPlugin` 移出 `PROTECTED_SOURCE_WRITE_ROUTES`（调试免令牌） |
| `ui/main/my/MyFragment.kt` + `res/xml/pref_main.xml` | 设置页新增「插件」入口（我的 → 插件），点击进入 `ConfigActivity` 的 `pluginConfig` 页 |
| `ui/config/ConfigTag.kt` + `ui/config/ConfigActivity.kt` | 新增 `ConfigTag.PLUGIN_CONFIG` 及路由 `replaceFragment<PluginManageFragment>`；插件页右上角改为溢出菜单（`R.menu.plugin_manage`：导入插件 / 删除插件），其余页面仍是搜索 |
| `res/menu/plugin_manage.xml` | 新建：插件页溢出菜单（`action_import_plugin` / `action_delete_plugin`） |
| `app/proguard-rules.pro` | `-keep PluginManager` / `PluginManager$PluginInfo`（防止 R8 删改 Gson 反射字段） |
| `res/values/strings.xml`、`res/values-zh/strings.xml` | 新增 `plugin_manage` / `plugin_list` / `plugin_edit_keywords` / `plugin_import` / `plugin_delete` 等文案 |
| `ui/config/BackupConfigFragment.kt` | **修复恢复备份闪退**：监听器改在 `onDestroyView` 注销，`listView?.post` 空安全 |
| `ui/config/OtherConfigFragment.kt` | 同上：`listView?.post` / 注销移到 `onDestroyView` |
| `ui/config/ThemeConfigFragment.kt` | 同上：注册移到 `onViewCreated`，注销移到 `onDestroyView`，`listView?.post` |

### 数据位置

插件以 JSON 文件存放在应用私有目录：
`/data/data/<应用包名>/files/plugins/<插件id>.json`

首次打开（或首次触发搜索过滤）时，若 `files/plugins/search_keyword_filter.json` 不存在，就把
`assets/plugins/search_keyword_filter.json` 拷一份过去作为初始定义。
**文件一旦存在就永不覆盖**：之后这个文件里的 JS、config、settings 全由数据更新（推 JSON / 导入）负责。

---

## 二、插件格式 & 钩子

插件 = 一个 JSON 对象 + 一段 JS（+ 可选的设置表单声明）：

```json
{
  "id": "search_keyword_filter",
  "name": "搜索关键词屏蔽",
  "version": "1.1.1",
  "author": "内置",
  "description": "搜索结果中过滤掉书名/简介含屏蔽词的条目（每条屏蔽词可单独选择屏蔽范围）",
  "enabled": true,
  "config": "{\"keywords\":[{\"word\":\"关键词1\",\"name\":true,\"intro\":true}]}",
  "settings": "{\"title\":\"屏蔽词设置\",\"fields\":[{\"type\":\"keywordList\",\"key\":\"keywords\",\"label\":\"屏蔽词\",\"hint\":\"每行一个关键词\",\"flags\":[{\"key\":\"name\",\"label\":\"书名\",\"default\":true},{\"key\":\"intro\",\"label\":\"简介\",\"default\":true}]}]}",
  "code": "function onSearchResult(books, keyword, config) { return books; }"
}
```

- `id`：唯一标识，只允许字母/数字/下划线/横线
- `config`：字符串化的 JSON（插件自己解释）
- `settings`：**可选**，字符串化的 JSON —— 插件自己声明的设置表单，App 通用渲染（见下）
- `code`：JS 代码（Rhino 引擎，Legado 书源同一套）
- 只有 `enabled == true` 的插件会执行

### settings：插件自己声明的设置表单（通用渲染）

`settings` 是「表单描述」，App 完全不认识具体插件，只按 `fields[].type` 渲染控件、按 `key` 读写 `config`：

```json
{
  "title": "屏蔽词设置",
  "fields": [
    {
      "type": "keywordList",
      "key": "keywords",
      "label": "屏蔽词",
      "hint": "每行一个关键词（一次性输入，换行分隔）",
      "flags": [
        {"key": "name",  "label": "书名", "default": true},
        {"key": "intro", "label": "简介", "default": true}
      ]
    }
  ]
}
```

支持的字段类型（`type`）：

| type | 渲染 | 写回 config 的形状 |
|---|---|---|
| `keywordList` | 条目列表，交互方式由字段属性控制（见下）：`input` / `deleteGesture` / `confirmDelete`；每个条目行按 `flags` 生成勾选框（默认值取 `flag.default`，缺省 true） | `[ {"word":"条目", "<flagKey>": true/false, ...}, ... ]` |
| `text` | 多行文本框 | 字符串 |
| `bool` | 开关 | 布尔 |
| `custom` | **插件自带 HTML 设置页**：由 WebView 承载（字段在 settings 里写 `{"type":"custom","html":"<!doctype html>…"}`，可省略 `key`） | 由 HTML 通过 `LegadoPlugin.saveConfig(json)` 自行提交（必须合法 JSON 对象） |

- `flags` 是可选项：`keywordList` 不写 `flags` 就是纯条目列表；写几个 flag 就有几列勾选框——范围选项是数据，不是代码

`keywordList` 字段的交互属性（也是数据，不用改 App）：

| 属性 | 取值 | 默认 | 作用 |
|---|---|---|---|
| `input` | `"single"` / `"multiline"` | `"single"` | `single`：上方单条输入框 +「添加」按钮（点「添加」或键盘完成键进列表；点对话框「确定」时输入框里那条也算已添加；粘贴多行按换行拆成多条）；`multiline`：上方多行文本框，每行一个条目 |
| `deleteGesture` | `"longPress"` / `"none"` | `"longPress"` | 长按条目行删除（`none` = 不提供长按删除；`multiline` 下删除就是改文本框） |
| `confirmDelete` | `true` / `false` | `true` | 长按删除时是否先弹确认框 |
`custom` 字段（WebView 设置页，布局 100% 由插件决定）：

- 插件 HTML 里通过 `window.LegadoPlugin` 读写 config：
  - `LegadoPlugin.getConfig()` → 当前 config 的 JSON 字符串
  - `LegadoPlugin.saveConfig(json)` → 校验并保存（保存成功后自动关闭设置页）
  - `LegadoPlugin.close()` → 关闭设置页（不保存）
  - `LegadoPlugin.isNightTheme()` → 当前是否深色主题（供 HTML 切样式）
- 安全限制：**不允许联网**——WebView 里所有 `http://` / `https://` 子资源请求都会被拦截；HTML 请用内联 `<style>` / `<script>`；禁用文件访问
- WebView 高度固定为屏幕约 62%，内容超出时在网页内滚动（对话框「关闭」按钮不会被挤掉）
- 现成示例：`plugins/search_keyword_filter_webui.html`（源码）+ `plugins/search_keyword_filter_webui.json`（可直接推给手机的插件 JSON，settings 换成 custom HTML 版屏蔽词设置页，config 已带上你手机当前的 10 个屏蔽词）

- 插件没写 `settings`（空/解析失败）→ App 回退为「原始 config JSON 编辑器」（校验合法 JSON 后保存）
- 设置对话框点「确定」→ 各字段 UI 值写回 `config` 并 `PluginManager.saveConfig(pluginId, json)` 落盘；点「取消」不保存
- 表单内容装在限高 ScrollView 里（屏幕约 55%，见 `MaxHeightScrollView`）：条目再多也只在表单区域内滚动，**「确定 / 取消」按钮始终可见可点**（修复屏蔽词多时按钮被挤出屏幕的问题）
- 插件条目副标题里的「已配置 XX N 个」也来自 schema：取第一个 `keywordList` 字段的 `label` 和其数组长度

**内置「搜索关键词屏蔽」的 config（v1.1.1，每个关键词一条独立规则）**：

```json
{
  "keywords": [
    {"word": "媚黑", "name": true,  "intro": false},
    {"word": "猎奇", "name": false, "intro": true},
    {"word": "重口", "name": true,  "intro": true}
  ]
}
```

- `word`：关键词
- `name`：是否匹配**书名**；`intro`：是否匹配**简介**；缺省/true = 屏蔽，显式 `false` = 不匹配
- JS 侧兼容旧格式：`keywords` 里若出现纯字符串，按「书名+简介都屏蔽」处理（所以旧 config 直接可用，无需迁移）
- JS 侧把 `article`/`kind` 之类的新匹配维度加上去 = 改插件 JSON 里的 `code` 和 `settings.flags`，`POST /savePlugin` 推一次即可，**不用重装 APK**

### 更新插件（不改 APK）

装好本版 APK 后，插件的一切变化都只发生在数据层：

1. **App 内**：我的 → 插件 → 右上角 ⋮ → **导入插件** → 粘贴完整插件 JSON（同 id 即覆盖更新）
2. **Web 接口**：`POST http://<手机IP>:1122/savePlugin`，body 是完整插件 JSON（示例见第四节「2. 保存插件」）
3. **改配置**：长按插件条目进设置表单；或直接 `savePlugin` 改 `config` 字段

> 首次安装（或删除后重建）时内置插件从 `assets/plugins/search_keyword_filter.json` 播种；
> 已存在的插件文件**不会被 APK 里的 asset 覆盖**，所以升级 APK 不会冲掉你调过的词表和设置。

### 目前支持的钩子

**`onSearchResult(books, keyword, config)` → 过滤后的数组**

- `books`：某书源的搜索结果数组，元素字段：
  `bookUrl, name, author, kind, intro, latestChapterTitle, wordCount, origin, originName, type`
- `keyword`：本次搜索词
- `config`：`JSON.parse(plugin.config)`
- 返回 `null`/`undefined` = 不修改；返回数组则用数组里的 `bookUrl` 重新筛选原始结果
- 异常被捕获并写日志（`AppLog`），不会破坏搜索

内置插件「搜索关键词屏蔽」的默认代码：

```javascript
function onSearchResult(books, keyword, config) {
    var keywords = (config && config.keywords) || [];
    if (!keywords.length) { return books; }
    var out = [];
    for (var i = 0; i < books.length; i++) {
        var b = books[i];
        var hit = false;
        for (var k = 0; k < keywords.length && !hit; k++) {
            var item = keywords[k];
            var w = "", useName = true, useIntro = true;
            if (typeof item === "string") {
                w = item;                       // 旧格式：字符串，书名+简介都屏蔽
            } else if (item && typeof item === "object") {
                w = item.word;
                useName = item.name !== false;
                useIntro = item.intro !== false;
            } else {
                continue;
            }
            w = String(w || "").replace(/^\s+|\s+$/g, "").toLowerCase();
            if (!w) { continue; }
            if (useName && String(b.name || "").toLowerCase().indexOf(w) >= 0) {
                hit = true;
                break;
            }
            if (useIntro && String(b.intro || "").toLowerCase().indexOf(w) >= 0) {
                hit = true;
                break;
            }
        }
        if (!hit) { out.push(b); }
    }
    return out;
}
```

> 匹配为「包含」且忽略大小写；每个关键词只看自己被勾选的范围（书名 / 简介），默认两个都屏蔽。

以后要加新的**钩子**（如正文替换、书籍信息加工），才需要在 `PluginManager` 里加一个钩子分发函数 +
在对应调用点埋一行（这属于 App 侧能力）。
但只要钩子存在，具体某个插件**做什么/怎么配**都只是插件 JSON 的事：改 `code`、`config`、`settings`
然后 `POST /savePlugin` 推一次——不重装 APK。

---

## 三、App 内 UI（二级设置页）

我的 → **插件** 会进入一个独立的设置页（标题「插件管理」），不是弹窗：

1. **已安装插件** 分类：每个插件一行（`PluginSwitchPreference`）
   - **点击条目 / 点击右侧开关** → 切换启用/停用（打开 = 启用，关闭 = 停用），立即生效并落盘（无需再点保存）
   - **长按条目** → 进入**该插件自己的设置**：
     - 插件写了 `settings` → **按 schema 通用渲染的表单**（见第二节「settings」与下文）
     - 插件没写 `settings` → 编辑它的 `config` JSON（校验必须是合法 JSON，否则不保存）
   - 每行的副标题显示 描述 / 版本 / 作者，内置插件额外显示「已配置屏蔽词 N 个」
   - 返回该页面（`onResume`）会重建列表，Web 接口刚改过的插件状态也能同步
2. 右上角 **⋮ 溢出菜单**（`R.menu.plugin_manage`，由 `ConfigActivity` 按 `configTag` inflate）：
   - **导入插件**：粘贴上面的插件 JSON 即可（可覆盖同名 id 或新增）
   - **删除插件**：列出自定义插件，点选确认后删除（内置插件不可删，只能停用）

> 设置页底部不再放与插件无关的动作项；旧版对话框方案 `PluginManageDialog.kt` 已删除。
>
> ⚠️ 实现注意：androidx 的开关布局 `preference_widget_switch_compat.xml` 里 SwitchCompat 是
> `clickable=false`，开关的点击冒泡到整行、由 androidx 装在 `itemView` 上的 click 监听器完成切换；
> **不能**覆盖 `itemView.setOnClickListener`，否则开关会点不动（试过，已回退）。入口只能挂长按。

### 通用设置表单（长按插件条目进入，由插件 JSON 的 `settings` 驱动）

下面是内置「搜索关键词屏蔽」的表单表现（`keywordList` 字段 `keywords`，`flags` = 书名/简介）：

- **添加**：上方单条输入框输入一个关键词 → 点「添加」（或键盘上的完成键）→ 关键词立刻进下方列表、输入框清空；
  也可以**输入后直接点对话框的「确定」**，输入框里那个词会一并加入并保存（输入过一次就算完成添加）
  - 输入已存在的词 → 提示「已在列表中」，不重复添加
  - 粘贴含换行的文本 → 自动按换行拆成多个关键词逐条加入
- **列表**：每个关键词一行：`关键词文本` + 按 `flags` 生成的勾选框（这里就是 `☑书名` `☑简介`）
  - 两个都勾（默认）= 书名或简介命中即屏蔽
  - 只勾「书名」= 仅书名命中才屏蔽（简介命中不管）
  - 只勾「简介」= 仅简介命中才屏蔽
- **删除**：**长按某个关键词行** → 弹确认框「确定从屏蔽词中删除「xxx」？」，确认后从列表移除
- 新加入的条目按 `flag.default` 初始化勾选；列表为空时显示「暂无条目」
- 点对话框的「确定」→ 写回该字段 `key`（这里是 `config.keywords`）为对象数组，并顺手清掉 1.0.0 遗留的全局 `fields`；点「取消」不保存任何改动
- 保存后插件条目副标题里的「已配置 XX N 个」会刷新
- 表单长什么样、有哪些范围选项、范围默认勾不勾，**全部来自插件 JSON 的 `settings`**：
  想加「作者」「分类」范围 → 在 `settings.flags` 里加两项、在 JS 里加对应判断 → 推 JSON 即可

### 已知问题修复（本轮一并完成）

### 插件的开放度（能做到什么、做不到什么）

**现在就能，且不用改 APK：**

- 新增/覆盖任意插件（JS 钩子 + 自定义 config + 自定义设置表单），App 内粘贴 JSON 或 `/savePlugin`
- 改过滤/处理逻辑 = 改 `code`；改配置项 = 改 `config`；改设置界面 = 改 `settings`
  - `settings.fields` 的类型有 `keywordList`（`input`/`deleteGesture`/`confirmDelete` 控制交互，每行若干勾选框）、`text`、`bool`
  - 想给插件换一组勾选项（比如 书名/作者/分类/简介 四个范围）→ 只改 `flags`
  - 想换输入/删除交互（单条 vs 多行、长按删 vs 不删、删前确认）→ 只改 `input` / `deleteGesture` / `confirmDelete`
- 每个插件的 `version`/`description`/`author` 都在数据里，副标题和设置页里的信息自动跟着变
- 同时启用多个插件：`PluginManager.filterSearchBooks` 会按插件顺序依次串起来执行

**要加新能力时，需要一次 App 侧改动（属于框架扩展，不是插件更新）：**

- 目前**唯一的钩子点是 `onSearchResult`**（书源搜索结果过滤）。要介入其它环节（正文替换、书籍信息加工、
  搜索词改写、UI 层……）需要在对应调用点加钩子分发函数；加完以后该钩子的所有插件逻辑仍然是 JSON 数据
- 设置表单只支持 `keywordList` / `text` / `bool` 三种字段渲染；要更复杂的控件（下拉、颜色、子表单等）得在 App 里加一种 field type
  （`custom` 类型已实现：插件自带 HTML/CSS/JS 设置页，App 用 WebView 承载，布局完全由插件决定）
- **不能改界面布局**：插件跑在 Rhino JS 沙箱里，没有给插件挂 Activity/Fragment/View 的能力，
  只能改数据（config）和影响钩子处理过的数据（比如过滤结果）；设置页也只是「按 schema 生成的标准表单」
- 插件的 JS 只能拿到传给钩子的参数（books/keyword/config）和 Rhino 里的基础 JS 环境，
  没有开放网络/文件/系统 API 的注入（跟书源 JS 一样是隔离的，不能乱来）

一句话：**数据层面已经全开放了**（新增插件、改逻辑、改配置 UI、改范围选项，全是推 JSON）；
**界面布局/新交互入口这类宿主能力**则由 App 提供固定骨架，插件只负责往骨架上填数据，
不能像浏览器扩展那样自己画 UI 或注入页面。

### 已知问题修复（本轮一并完成）

| 问题 | 原因 | 修复 |
|---|---|---|
| 恢复备份时闪退 `NPE: View.post on null`（`BackupConfigFragment`） | Fragment 实例在 `ConfigActivity.recreate()` 后被复用，视图已销毁但 SharedPreferences 监听器未注销（注销写在 `onDestroy`），回调里 `listView` 为 null | 三个配置 Fragment 的注销改到 `onDestroyView`，`listView.post` → `listView?.post` |
| `/getPlugins` 返回 `{"a","b","c","d"}` 字段丢失 | R8 把 `PluginInfo` 无注解字段常量折叠/删改 | 字段加 `@SerializedName` + proguard `-keep` |
| `/testPlugin` 报「Web 书源访问令牌未配置或不正确」 | 三个插件 POST 路由在 `PROTECTED_SOURCE_WRITE_ROUTES` 里 | 移出该集合，仅局域网内可用 |

---

## 四、Web 调试接口（App 内置 Web 服务，默认 :1122）

先确保 App 的「Web 服务」已开启（我的 → Web 服务）。以下接口和 `getBookSources` 等在同一端口：

### 1. 列出插件
```
GET http://<手机IP>:1122/getPlugins
```
返回 `{"isSuccess":true,"data":[{"id":"search_keyword_filter","name":"搜索关键词屏蔽",...}]}`

### 2. 保存插件（新增/覆盖，这就是插件「更新」的通用方式）
```
POST http://<手机IP>:1122/savePlugin
Content-Type: application/json

{ "id":"my_filter", "name":"我的过滤", "version":"1.0.0", "enabled":true,
  "config":"{\"keywords\":[\"广告\"]}", "settings":"", "code":"function onSearchResult(books, keyword, config){ ... }" }
```
同 `id` 即整份覆盖（含 `version`/`settings`/`code`/`config`），所以**改插件 = 推一份新 JSON**：

```bash
# 例：给内置插件升级——把 v1.1.1 定义（含 settings 与新 JS）推回去，
# 同时保留你现有的 5 个屏蔽词与 enabled 状态：
curl -X POST http://192.168.5.117:1122/savePlugin -H "Content-Type: application/json" --data-binary @search_keyword_filter.json
```

### 3. 改屏蔽词（先取插件 → 改 config → 存回）
```bash
# 1) 取插件：GET /getPlugins，把 data[0].config 改成
#    {"keywords":[{"word":"广告","name":true,"intro":true}]}
# 2) 把改好的整个对象 POST 回 /savePlugin
```
或直接一次测试新 config：
```
POST http://<手机IP>:1122/testPlugin
{"id":"search_keyword_filter","keyword":"穿越",
 "plugin":{"id":"search_keyword_filter","config":"{\"keywords\":[\"广告\"]}",
           "code":"function onSearchResult(books,k,c){...}"}}
```
（`plugin` 传了就优先用它，不落盘；不传 `plugin` 就按 `id` 用已保存的插件。）

### 4. 调试钩子（不落盘，直接看过滤效果）
```
POST http://<手机IP>:1122/testPlugin
Content-Type: application/json

{
  "id": "search_keyword_filter",
  "keyword": "穿越",
  "books": [
    {"bookUrl":"https://x/1","name":"广告·穿越","author":"A","kind":"玄幻","intro":""},
    {"bookUrl":"https://x/2","name":"正常穿越","author":"B","kind":"都市","intro":""}
  ]
}
```
- `books` 不传 → 用内置两条示例数据
- 返回过滤后的书籍数组 JSON；内置插件 config 无关键词时原样返回
- 若插件 JS 报错 → `{"isSuccess":false,"errorMsg":"..."}`

### 5. 删除自定义插件
```
POST http://<手机IP>:1122/deletePlugin
{"id":"my_filter"}
```
内置插件 `search_keyword_filter` 不可删（会返回错误提示）。

> 这三个 POST 路由**已移出** `PROTECTED_SOURCE_WRITE_ROUTES`，不需要 `x-legado-token`，方便直接调试；
> 仅在开启 Web 服务的可信局域网内可用（GET `/getPlugins` 本来就不需要令牌）。

---

## 五、构建与安装

### 方法 A：GitHub Actions（无需本地环境）
1. 把补丁推到 fork 的分支（见下）：
   ```
   git clone https://github.com/<你>/legado.git
   cd legado
   git apply 路径/plugin-system.patch
   git checkout -b feat/plugin-system
   git add -A && git commit -m "feat: 插件系统 + 搜索关键词屏蔽"
   git push -u origin feat/plugin-system
   ```
2. fork 仓库里 **Actions → Test Build → Run workflow → 选 feat/plugin-system** → 等几分钟
3. 在运行记录里下载 artifact `legado.app.release`（内含 `legado_..._universal_*.apk` / `..._arm_*.apk`）

### 方法 B：本地构建
需要 JDK 21、Android SDK（platform android-36、build-tools 36.0.0、platform-tools）。
```
./gradlew :app:assembleRelease -ParmOnly=true
# 或完整 universal：./gradlew :app:assembleRelease
```
产物：`app/build/outputs/apk/app/release/app-app-release.apk`。

> 本机自测时我们用的是：
> - JDK 21（TUNA Adoptium 镜像）
> - Android cmdline-tools + `platforms;android-36` + `build-tools;36.0.0`
> - Gradle 8.14.4（Tencent 镜像）
> - settings.gradle 临时加了阿里云 maven 镜像（**仅本地构建用，不要提交**）
> - **Windows 注意**：KSP2（本项目 KSP 2.3.12）要求工程目录与 Gradle 用户目录在**同一盘符**，
>   否则报 `this and base files have different roots`（google/ksp#1079）。
>   工程在 D 盘时需设置 `GRADLE_USER_HOME=D:\gradle-home`（`build_legado.py` 已处理）。
> - r8 9.1.29（Kotlin 2.4 需要）不在 maven 仓库，已从 `storage.googleapis.com/r8-releases`
>   下载放到 `toolchain/local-maven` 本地仓库。

### 已构建产物（本机）

**① 并存测试版（推荐先装这个验证，不覆盖手机里已有的 Legado）**

| 项 | 值 |
|---|---|
| 文件 | `legado-plugin-test-sidebyside.apk` |
| 大小 | 21,928,873 字节 |
| 包名 / 标签 | `com.legado.app.plugintest` / 桌面显示「Legado·插件测试」 |
| 版本 | `3.26122100`（versionCode 38522） |
| 架构 | arm64-v8a + armeabi-v7a（`-ParmOnly=true`） |
| 签名 | 官方 legado 证书（CN=legado，SHA-256 `93a28468…1563e`） |
| SHA-256 | `3889c4b48032b7d34c32805d2c138c7837177f1462ed3a07031154961b2208e5` |
| 内容 | **数据驱动架构版**：插件 JSON 的 `settings` 驱动设置界面（字段类型 `keywordList` / `text` / `bool` / **`custom`（WebView + 插件自带 HTML，布局完全由插件决定）**；`keywordList` 交互参数 `input`/`deleteGesture`/`confirmDelete` 也在 schema 里）；**设置表单限高滚动（`MaxHeightScrollView`）：屏蔽词再多也不把「确定/取消」按钮挤出屏幕**；内置插件只在文件不存在时从 `assets/plugins/search_keyword_filter.json` 播种一次、永不覆盖；插件二级设置页（点击开关启停、长按条目进设置、右上角 ⋮ 导入/删除）+ 关键词屏蔽 v1.1.1 + 恢复备份闪退修复 + 插件 JSON 防混淆 + 插件接口免令牌 |

> 与官方版包名不同（`com.legado.app.plugintest`），可与手机里现有 Legado 同时安装，
> 数据、书源互相独立，不读取也不影响原有书架/书源。验证完可直接卸载。
> 做法：临时把 `app/build.gradle` 的 `applicationIdSuffix` 改为 `.plugintest`、
> `google-services.json` 的 `com.legado.app.release` 同步改为 `com.legado.app.plugintest`
> （即官方 workflow 生成共存版 releaseA 的同一套做法），验证完已改回。

**② 正式包名版（验证通过后再用，会覆盖官方 release 版并保留数据）**

| 项 | 值 |
|---|---|
| 文件 | `legado-plugin-release.apk` |
| 大小 | 21,908,557 字节 |
| 包名 / 版本 | `com.legado.app.release` / `3.26122022`（versionCode 38522，高于官方最新 beta 38521） |
| 架构 | arm64-v8a + armeabi-v7a（`-ParmOnly=true`） |
| 签名 | 官方 legado 证书（同 ①） |
| SHA-256 | `731cd78321eb292645de391d964275db57d50d31a90573f5b1ea1602564a4383` |
| 内容 | ⚠️ **旧构建**（不含本轮数据驱动重构 / 二级页面 / 闪退修复 / 防混淆修复），待测试版验证通过后重新构建 |

> 注：源码里 `app/build.gradle` 的 `versionCodeValue` 默认值 30000 改成了 38522（否则
> versionCode 低于官方 38521，安装会被系统判为降级而失败）；GitHub Actions 构建时
> 会自动按提交数计算版本号，不受影响。

---

## 六、自测清单（装好 APK 后）

**先用并存测试版（Legado·插件测试）验证，不覆盖原 App：**

1. **先卸载手机上的旧「Legado·插件测试」**，再安装新的 `legado-plugin-test-sidebyside.apk`
   （SHA-256 `3889c4b4…08e5`）→ 桌面「Legado·插件测试」，与原 Legado 共存
2. 打开测试版 → 我的 → 插件 → 应进入**独立的设置页「插件管理」**：
   - 分类标题「已安装插件（点击=启用/停用，长按=设置）」，下面一行「搜索关键词屏蔽」，右侧有**开关**且为开启
   - 页面**右上角是 ⋮ 菜单**，点开有「导入插件」「删除插件」两项
3. **点击「搜索关键词屏蔽」这一行（或直接点右侧开关）** → 开关应能正常切换（弹出「已停用/已启用」提示）；
   返回“我的”再进“插件”，状态应保持
4. **长按「搜索关键词屏蔽」这一行** → 弹出**通用渲染的**设置表单（标题「搜索关键词屏蔽 · 屏蔽词设置」）：
   上方单条输入框 +「添加」按钮、下方每个关键词一行（带「书名」「简介」两个勾选框且默认都勾着）→
   取消某个词的「书名」只留「简介」→ 确定 → 返回后副标题「已配置屏蔽词 N 个」
   - **本条重点修复**：屏蔽词加到很多条（10+、20+）时，表单区域内部滚动，对话框底部的「确定 / 取消」应始终可见可点
   - 长按某个关键词行 → 弹「删除「xxx」？」→ 确认后该行消失 → 点「确定」保存
   - ⚠️ 新包首次启动时，手机上**旧的**插件文件（没有 `settings` 字段）不会被自动升级，
     长按会退化成「原始 JSON 编辑」——这正好用来演示下一步的**不重装更新**
5. **演示「不重装 APK 就能更新插件」**（Web 免令牌）：
   ```bash
   # 把数据目录里的内置插件定义（含 settings + 新 JS + 新 config）推给手机
   curl -X POST http://192.168.5.117:1122/savePlugin -H "Content-Type: application/json"         --data-binary @search_keyword_filter.json
   ```
   - `search_keyword_filter.json` = 本仓库 `legado-src/legado-master/app/src/main/assets/plugins/search_keyword_filter.json`
     的副本，但把 `config` 改成你现有的 5 个词（对象数组格式），例如：
     ```json
     {"keywords":[
       {"word":"黑人","name":true,"intro":true},
       {"word":"媚黑","name":true,"intro":true},
       {"word":"虐主","name":true,"intro":true},
       {"word":"重口","name":true,"intro":true},
       {"word":"猎奇","name":true,"intro":true}
     ]}
     ```
   - 再长按插件条目 → 应变成**通用渲染表单**（单条输入 +「添加」+ 每词两勾选 + 长按删除），`version` 变 1.1.1
   - 用 `GET /getPlugins` 看返回里多了 `"settings"` 字段
6. **验证每条关键词的独立范围**：
   ```
   curl -X POST http://<手机IP>:1122/testPlugin -H "Content-Type: application/json" -d ^
   "{"id":"search_keyword_filter","keyword":"x","books":[{"bookUrl":"1","name":"书名命中词","intro":""},{"bookUrl":"2","name":"无关","intro":"简介命中词"}]}"
   ```
   若该词只勾了「书名」，返回应只剩 `bookUrl:"2"`；只勾「简介」则只剩 `"1"`；两个都勾则返回空数组
7. **验证「新增插件不重装」**：随便造一个小插件 JSON（id/name/code，config `{}`，settings 可省），
   用 ⋮ → 导入插件 粘贴 或 `POST /savePlugin` 推入 → 列表里立刻出现 → 点开可启停 → 长按可编辑其 config
8. **回归恢复备份**：设置 → 备份与恢复 → 选一个本地备份恢复 → 应**不再闪退**；恢复后界面正常重建
9. **（可选）试 WebView 自定义布局设置页**——装好新包后，把仓库里的 `plugins/search_keyword_filter_webui.json` 推给手机：
   ```bash
   curl -X POST http://192.168.5.119:1122/savePlugin -H "Content-Type: application/json" \
        --data-binary @plugins/search_keyword_filter_webui.json
   ```
   再长按插件条目 → 设置页变成**插件自带 HTML**（顶部输入+「添加」、每行 书名/简介 勾选、长按词条弹删除确认、底部「保存」）。
   它和你现有 10 个屏蔽词完全兼容（JSON 里已带上）；以后想改这个设置页的布局，只改 `settings.fields[0].html` 再推一次即可，
   **不需要再动 App**。想换回原生表单：把 `assets/plugins/search_keyword_filter.json` 里的定义推回去即可
   （注意保留 `config` 里的词表）。
10. 想看真实搜索过滤：在测试版里导入 1~2 个书源，搜索一个词确认命中屏蔽词的书被过滤；停用插件 → 搜索恢复原样
11. 全部 OK 后再决定是否重建并安装 `legado-plugin-release.apk`（包名 `com.legado.app.release`，会升级覆盖原 Legado，数据保留）
