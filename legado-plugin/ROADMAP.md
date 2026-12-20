# 插件系统改进规划（Roadmap）

> 配套文档：`README.md`（现状与用法）、`plugin-system.patch`（改动集）。
> 时间：2026-12-21。原则：**能用数据表达的能力，就不写死进 APK**；每次不得不改 APK 时，把同一类能力一次做全。

---

## 0. 现状盘点（v1.1.1 数据驱动版）

已经做到的：

- 插件 = `files/plugins/<id>.json` 数据（id/name/version/author/description/enabled/config/settings/code），改数据即更新：`POST /savePlugin` 或 App 内 ⋮ →「导入插件」
- 钩子 1 个：`onSearchResult(books, keyword, config)`（书源搜索结果过滤，多插件按顺序管道）
- 设置表单 schema 化：`keywordList`（带 `input` / `deleteGesture` / `confirmDelete` 交互属性）、`text`、`bool`
- 内置插件只从 `assets/plugins/search_keyword_filter.json` 播种一次，永不覆盖
- Web 调试接口：`/getPlugins` `/savePlugin` `/deletePlugin` `/testPlugin`（免令牌，仅局域网）
- 二级设置页：点击开关启停、长按进设置、右上角 ⋮ 导入/删除

明确做不到 / 缺失的（本规划要解决的）：

| 缺口 | 影响 |
|---|---|
| 只有 1 个钩子点 | 插件只能"过滤搜索结果"，碰不到正文、目录、书籍信息 |
| 设置页只能放 3 种控件、且骨架固定 | 插件想做自己的布局/复杂表单必须改 APK |
| 没有更新/分发机制 | 插件要更新只能手动推 JSON，没有"仓库/检查更新" |
| 插件不随 Legado 备份 | 换机/恢复备份后 `files/plugins` 丢失 |
| 无执行超时 / 编译缓存 | 死循环 JS 能卡住搜索；高频搜索每次都重新 parse JS |
| 无权限模型、无来源/错误可见性 | 任意导入的 JS 能干什么全凭信任；出错了用户看不到日志 |

---

## 1. 目标形态

一个"小而真正可扩展"的插件平台：

1. **插件能做事的范围够广**：搜索、书籍信息、目录、正文四个环节都能介入（覆盖 Legado 用户 90% 的自动化需求）
2. **插件长什么样由插件决定**：至少设置页可以完全自定义（WebView）
3. **插件能像浏览器扩展一样更新**：有索引/仓库、版本比较、一键更新
4. **装一次就能一直玩**：新增逻辑/换布局/加选项/装新插件都不重装 APK

---

## 2. 分阶段规划

### P0 — 补齐"可玩性"（一次 APK，收益最大，待做）

| # | 事项 | 说明 | 改动面 | 是否重装 APK |
|---|---|---|---|---|
| P0-1 | **钩子扩容：正文 + 目录 + 书籍信息 + 搜索词** | 新增 4 个分发点，与 `onSearchResult` 同一套管道：<br>`onSearchKeyword(keyword, config)` → 改写/拦截搜索词<br>`onBook(book, config)` → 书籍信息加工（改名/简介/封面/标签）<br>`onChapterList(chapters, book, config)` → 目录过滤/重排/改名<br>`onContent(content, chapter, book, config)` → 正文净化/替换/去广告<br>插件是否实现某钩子：探测 `typeof onXxx === "function"`（无需声明），以后加第 5 个钩子也同理 | `PluginManager.kt` 加通用 `runHook(...)`；在 `SearchModel`、书籍详情/加入书架、目录加载、正文加载 4 个既有调用点各埋一行 | 是（一次性） |
| P0-2 | **执行健壮性**：超时 + 编译缓存 + 错误可见 | 每个钩子调用限时（如 2s，用 Rhino 已有的 `observeInstructionCount`/协程取消中断），超时记日志并放行（不破坏原流程）；按 `code` 哈希缓存编译后的 Rhino Script；插件条目下显示"最近错误" | `PluginManager.kt`（+ `RhinoScriptEngine` 复用 `compileString`） | 是（同一次） |
| P0-3 | **插件随备份走 + 导出** | `Backup.kt` 备份/恢复时带上 `files/plugins/*.json`；插件页 ⋮ 加"导出全部插件"（写文件/复制 JSON）；每个插件可单独复制 JSON | `Backup.kt`、`PluginManageFragment.kt` | 是（同一次） |
| P0-4 | **字段类型补齐** | `select`（下拉）、`number`、分组/小标题（`header`/`group`），仍全部由 `settings` 声明 | `PluginManageFragment.kt` | 是（同一次） |
| P0-5 | **保存前语法检查** | 导入/保存插件时用 Rhino 试编译 `code`，不通过则报错带行号、不落盘 | `PluginManager.save/importPlugin` | 是（同一次） |

**P0 完成后的玩法举例**：去广告/净化正文、章节过滤、书名清理、来源白名单/黑名单、搜索词同义词改写、书架书籍自动打标签……全部推 JSON 实现。

### P1 — 布局自由：`custom` 设置字段（WebView） ✅ **已实现（2026-12-21 构建）**

- `settings.fields` 新增 `type: "custom"`：插件 JSON 内嵌一段 HTML/CSS/JS（`html` 字段），App 用一个 WebView 承载该设置页，桥接：`LegadoPlugin.getConfig()` → 当前 config JSON；`LegadoPlugin.saveConfig(json)` → 写回并关闭
- 好处：设置页长什么样、怎么交互，**完全由插件决定**，改布局 = 改 JSON，不重装 APK
- 已交付：`custom` 字段（WebView + `LegadoPlugin` 桥：getConfig/saveConfig/close/isNightTheme，禁联网、禁文件访问）+ 示例 `plugins/search_keyword_filter_webui.json`；同时修复设置表单无高度上限导致「确定/取消」按钮被挤出屏幕的问题（`MaxHeightScrollView`，上限约 55% 屏高）
- 安全边界：WebView 禁用文件访问/网络默认关（或声明 `permissions:["net"]` 才给）；桥接只暴露 config 读写
- 成本：中等（WebView + JS bridge + 主题明暗适配）
- 可顺带支持 `settings.fields[].visibleWhen`（按 config 值条件显示字段）

### P2 — 更新与分发：插件仓库

1. **索引格式** `pluginRepo.json`（一个静态 URL 或本地文件）：
   ```json
   {
     "name": "我的插件源",
     "plugins": [
       {"id": "search_keyword_filter", "name": "搜索关键词屏蔽", "version": "1.1.2",
        "author": "内置", "description": "...", "url": "https://.../search_keyword_filter.json",
        "sha256": "..."}
     ]
   }
   ```
2. **设置页新增"插件仓库"入口**：添加索引 URL → 列出可安装/可更新（比较本地 `version`）→ 一键拉取、校验 sha256、`savePlugin`
3. **单个插件"检查更新"**：插件 JSON 可带 `homepage`/`updateUrl`，详情页点一下检查并覆盖更新
4. 仓库不可用时的兜底保持现状：粘贴 JSON / 文件导入 / `/savePlugin`

> 这一步做完，"像浏览器扩展一样更新"就成立了：插件作者发一个新 JSON、更新索引，用户端点"更新"即可。

### P3 — 沙箱与生态（长期）

- **权限/来源标记**：插件 JSON 可声明 `permissions`（如 `net` 让 `fetch` 可用？默认 JS 仍零系统能力）；详情页显示来源（内置/导入/仓库）与权限
- **Web 调试增强**：`/validatePlugin`（只校验不保存）、`/getLogs`（最近插件错误）、`/testPlugin` 支持指定任意钩子
- **示例插件库**：随 APK 播种 2~3 个示例（正文去广告、书名清理、来源过滤），既是玩法也是模板
- **文档/模板**：`plugin-template.json` + 钩子字段完整参考

---

## 3. 建议的执行顺序与取舍

- **如果只做一件事** → P0-1（钩子扩容）。现在"只能过滤搜索结果"是最大瓶颈；正文/目录/书籍三个钩子一开，插件生态立刻成立，且完全不牺牲热更新原则
- **第二件** → P1（`custom` WebView 设置页）。这是对你"布局能不能改"的直接回答：能，从此设置页由插件自带 HTML 决定
- P2 仓库在有多人分享需求时再做；自用阶段 P0-3 导出/备份已够
- **不做**：插件自绘主界面/注入 Legado 现有 Activity 的 UI（系统升级即碎、维护成本远超收益）；给插件开放文件/网络 IO 的默认权限（安全面太大，只按权限声明按需给）

---

## 4. 本规划遵守的"不重装"检查清单

以后每次想动 APK 前先问：

1. 这是"新数据"还是"新能力"？——新数据（词表、逻辑、文案、范围、交互参数、布局 HTML）必须是 JSON，不能进代码
2. 要加的是"新控件类型"还是"新控件样式"？——样式用 schema 属性/HTML 表达，只有全新渲染机制才改包
3. 要加的是"新钩子点"还是"新钩子逻辑"？——逻辑永远在插件的 `code` 里，钩子点一次加齐一组（搜索/书籍/目录/正文）
4. 一次 APK 改动能不能把同类缺口一次做完？——能就别留第二次（v1.1.0→v1.1.1 因交互方式没数据化而重装，就是反例）
