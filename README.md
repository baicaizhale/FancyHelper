# FancyHelper

<img src="pic/image.webp" alt="FancyHelper Logo" width="20%">

> 用说人话的方式管理你的 Minecraft 服务器。

[![文言](https://img.shields.io/badge/-文言(华夏)-D54B4B?style=flat)](README_LZH.md)
[![English](https://img.shields.io/badge/-English(US)-31C654?style=flat)](README_EN.md)

[![CI](https://github.com/baicaizhale/FancyHelper/actions/workflows/CI-Build-Release.yml/badge.svg)](https://github.com/baicaizhale/FancyHelper/actions)
[![License](https://img.shields.io/github/license/baicaizhale/FancyHelper?color=blue)](LICENSE)
[![Stars](https://img.shields.io/github/stars/baicaizhale/FancyHelper?color=yellow&logo=github)](https://github.com/baicaizhale/FancyHelper/stargazers)
[![Issues](https://img.shields.io/github/issues/baicaizhale/FancyHelper?color=red)](https://github.com/baicaizhale/FancyHelper/issues)
[![Download](https://img.shields.io/badge/download-builds-orange?logo=github)](https://fancy.baicaizhale.top/)

[![Ask DeepWiki](https://deepwiki.com/badge.svg)](https://deepwiki.com/baicaizhale/Fancyhelper)

---

每次想给玩家调个权限、改个配置都要翻半天 Wiki？背指令背到头疼？

FancyHelper 就是来解决这个问题的。装好之后，你在游戏里直接跟 AI 说需求，比如"把 baicaizhale 设成管理员"，它会自己生成对应的指令，问你确认，然后执行。不用背指令，不用翻文档。

## 功能

- **聊天式管理** — 输入 `/cli` 进入对话模式，像跟真人管理员聊天一样管服务器
- **初始化向导** — 第一次 `/cli` 会弹出初始化向导，一路点选就能配好语言、AI 提供商、搜索和网页抓取，答到哪存到哪，走完自动进入对话（随时可用 `/fancy init` 重跑）
- **AI 自动生成指令** — BYOK（自带 API Key），支持 DeepSeek、OpenAI 兼容端点、Anthropic 协议端点和 CloudFlare Workers AI，默认提供商是 DeepSeek
- **四种对话模式** — **普通**模式每条指令都确认；**YOLO** 模式同意协议后自动执行，但 `op`、`ban`、`stop` 等高危操作仍会确认；**SMART** 模式由 AI 结合上下文自判要不要先问你，明确交代的操作直接执行；**Plan** 模式先规划后执行，适合复杂任务
- **执行前确认** — 普通模式下 AI 生成的指令默认需要手动确认（`y`/`n`）才会执行，不会乱来
- **实时状态条** — 动作栏显示 AI 当前在干嘛（思考中 / 执行中 / 等你确认），流式输出逐字展示
- **内置 Wiki 搜索** — 自带 LuckPerms、EssentialsX、WorldEdit 等主流插件的文档预设（Skills），搜不到还能自动全网搜（Tavily / Metaso）
- **网页抓取** — 让 AI 用 `#webfetch` 读网页正文当参考资料（config 里可关）
- **Skill 技能系统** — 用 markdown 文档给 AI 注入指定插件的使用知识，支持在线市场一键安装更新
- **执行反馈闭环** — 指令跑完的结果会告诉 AI，错了它能自己改
- **文件操作工具** — 让 AI 读写服务器配置文件（`#read` / `#edit` / `#write`），首次使用需验证
- **MCP 客户端** — 连接外部 MCP 工具服务器，让 AI 调用任意外部工具扩展能力
- **待办清单** — AI 用 `#todo` 维护任务列表，书本内实时查看进度
- **偏好记忆** — AI 记住每位玩家的长期偏好（`#remember` / `#forget`）
- **会话恢复** — 对话记录持久化，`/cli resume` 随时接上上次没聊完的
- **自动更新** — 检测到新版本自动下载安装并热重载，无需重启服务器
- **多语言** — 插件界面支持简体中文 / English / 文言文，`config.yml` 一键切换
- **防死循环** — AI 如果开始重复操作或疯狂调用，会自动拦截

## 兼容性

| 服务端 | 版本 | Java |
|--------|------|------|
| Spigot | 1.18+ | 17+ |
| Paper（推荐） | 1.18+ | 17+ |

> 建议使用 Paper 及其下游分支（Purpur、Pufferfish 等）。Spigot 也能跑，但插件会在启动时给出警告，因为部分高级功能依赖 Paper 提供的 API。

**依赖：**
- [ProtocolLib](https://www.spigotmc.org/resources/protocollib.1997/) 5.4.0+ — **必需**，用于捕获命令输出和拦截系统消息。没有它会直接禁用插件。
  可以使用 `/fancy lib install protocollib` 命令自动下载安装（需要 OP 权限）。

## 演示

<video src="./pic/demo.mp4" controls width="100%" muted></video>

<details>
<summary>点击展开/收起插件预览图</summary>

<img src="./pic/1.webp" alt="FancyHelper预览图1" width="200"/>
<img src="./pic/2.webp" alt="FancyHelper预览图2" width="200"/>
<img src="./pic/3.webp" alt="FancyHelper预览图3" width="200"/>
<img src="./pic/4.webp" alt="FancyHelper预览图4" width="200"/>
<img src="./pic/5.webp" alt="FancyHelper预览图5" width="200"/>
<img src="./pic/6.webp" alt="FancyHelper预览图6" width="200"/>

</details>

## 快速开始

### 安装

1. 下载 `FancyHelper.jar`，丢进服务器的 `plugins` 文件夹
2. 同时装上依赖 ProtocolLib（注意对应你服务器的版本）
3. 重启服务器，配置文件会自动生成

### 配置 AI

插件需要你自己准备一个 AI 服务的 API Key（BYOK）。默认提供商是 DeepSeek：对话、联网搜索、网页抓取共用同一个 Key。最省事的走法是初始化向导：

1. 游戏里输入 `/cli`（或 `/fancy`），还没配置 key 会直接弹出初始化询问卡，点进向导；没弹就输 `/fancy init`
2. 跟着卡片点选：选语言 → 选 AI 提供商并把 API Key 直接发进聊天框 → 搜索和网页抓取按需选
3. 走完向导自动进入对话模式，直接打字就能用

不想走向导，也可以直接改 `config.yml`：把 `provider.ai` 改成 `deepseek`、`openai`、`anthropic` 或 `cloudflare`，填好对应的 `api_key` / `cf_key`。

原先默认的 FancyConsole 免费服务已停运。旧配置里 `provider.ai: fancy` 会自动按 DeepSeek 处理，填上 `deepseek.api_key` 即可继续使用。

**CloudFlare Workers AI 配置：**
教程详见 [![blog](https://img.shields.io/badge/创建Cloudflare的AI访问密钥-Blog-blue)](https://blog.baicaizhale.top/post/create-cf-key-for-fhai)

**OpenAI 兼容 API（DeepSeek、OpenAI 等）：**
教程详见 [![blog](https://img.shields.io/badge/OpenAI兼容端点配置指南-Blog-blue)](https://blog.baicaizhale.top/post/openai-compatible-providers)

**Anthropic 协议端点（Claude 官方 / 兼容网关）：** `config.yml` 里把 `provider.ai` 改成 `anthropic`，填好 `anthropic.api_url`（官方为 `https://api.anthropic.com`，也支持任意 Anthropic 协议中转网关）、`anthropic.api_key`、`anthropic.model`。`anthropic.max_tokens` 为单次响应上限（默认 8192），协议必填字段，无需改动。

**OpenAI Responses 协议：** `openai` 段新增 `protocol` 配置项，`chat-completions`（默认）走传统 Chat Completions 端点，`responses` 走 OpenAI Responses API（`/v1/responses`）。删除该行或填错值一律按 `chat-completions` 处理，旧配置无需任何改动。`api_url` 支持只写基础地址（自动补全端点路径），从旧端点地址切换时 `/chat/completions` 会自动替换为 `/responses`。

**MCP 工具服务器：**
教程详见 [![blog](https://img.shields.io/badge/MCP%20配置指南-Blog-blue)](https://blog.baicaizhale.top/post/mcp-config)

### 开用

- 游戏里输 `/cli` 或 `/fancy` 进入 AI 对话模式
- 直接打字说需求，比如"在当前位置生成一个 10x10 的石头平台"
- AI 会生成指令，你看没问题就确认执行

**常用交互：**

| 输入 | 作用 |
|------|------|
| `exit` | 退出 CLI 模式 |
| `stop` | 打断 AI 或取消当前操作 |
| `y` / `n` | 确认 / 取消执行 |
| `agree` | 同意用户协议，或开启 YOLO 模式 |
| `/cli yolo` | 切换到 YOLO 模式（自动执行） |
| `/cli smart` | 切换到 SMART 模式（AI 自判要不要先确认） |
| `/cli plan` | 进入 Plan 规划模式 |
| `/cli retry` | 重试上一次的 AI 响应 |
| `/cli exempt_anti_loop` | 临时关闭防死循环检测 |
| `/cli resume` | 恢复上次的历史会话 |
| `/cli new` | 开新会话，上下文清零 |
| `/cli compact` | 手动压缩当前会话的上下文 |
| `/cli skill list` | 查看已安装的 Skill |
| `/cli todo` | 打开待办清单书本 |
| `!消息` | 以 `!` 开头直接发聊天消息，不走 AI |

## 指令与权限

| 指令 | 描述 | 默认权限 |
| :--- | :--- | :--- |
| `/fancyhelper` | 插件主指令（别名：`/cli`, `/fancy`） | `fancyhelper.cli` |
| `/fancyhelper init` | 运行初始化向导 | `fancyhelper.init` |
| `/fancyhelper bind <key>` | 绑定 FancyConsole API Key（FancyConsole 服务已停运，当前不可用） | 所有玩家 |
| `/fancyhelper reload [target]` | 重载插件配置（可指定 `config` / `workspace` / `playerdata` / `skill` / `mcp` / `deeply`） | `fancyhelper.reload` |
| `/fancyhelper status` | 查看插件状态 | 所有玩家 |
| `/fancyhelper yolo` / `smart` / `normal` / `plan` | 切换对话模式 | 所有玩家 |
| `/fancyhelper settings` | 打开个人设置（流式输出、显示位置、声音等） | 所有玩家 |
| `/fancyhelper tools` | 管理文件操作工具（read / write）权限 | 所有玩家 |
| `/fancyhelper memory` | 管理 AI 偏好记忆 | 所有玩家 |
| `/fancyhelper new` | 开启新会话（上下文清零） | 所有玩家 |
| `/fancyhelper compact` | 压缩当前会话上下文 | 所有玩家 |
| `/fancyhelper resume` | 恢复历史会话 | 所有玩家 |
| `/fancyhelper todo` | 打开待办清单 | 所有玩家 |
| `/fancyhelper skill <list\|info\|load>` | Skill 技能列表 / 详情 / 加载 | `fancyhelper.skill.use` |
| `/fancyhelper skill <reload\|install\|upgrade>` | 管理 Skill（重载 / 安装 / 更新） | `fancyhelper.skill.admin` |
| `/fancyhelper mcp tools` | 查看 MCP 外部工具 | 所有玩家 |
| `/fancyhelper checkupdate` | 检查插件更新 | 所有玩家 |
| `/fancyhelper upgrade` | 下载并安装新版本 | `fancyhelper.reload` |
| `/fancyhelper notice` | 查看插件公告 | `fancyhelper.notice` |
| `/fancyhelper lib install protocollib` | 下载并安装 ProtocolLib 依赖 | OP |

| 权限 | 描述 | 默认 |
| :--- | :--- | :--- |
| `fancyhelper.cli` | 允许使用 CLI 模式 | OP |
| `fancyhelper.init` | 允许运行初始化向导（`/fancy init`） | OP |
| `fancyhelper.reload` | 允许重载配置 | OP |
| `fancyhelper.notice` | 允许查看插件公告 | OP |
| `fancyhelper.skill.use` | 允许使用技能命令 | OP |
| `fancyhelper.skill.admin` | 允许管理技能 | OP |
| `fancyhelper.admin` | 允许写入服务器级记忆（server memory） | OP |

## 常见问题

**日志里刷 `[WARN]: Failed to update secure chat state for <player>: 'Chat disabled due to missing profile public key. Please try reconnecting.` 警告？**

这是 Minecraft 的 `enforce-secure-profile` 安全聊天验证导致的，不是本插件的锅。
FancyHelper 会自动尝试把 `server.properties` 里的这个选项改成 `false`，改完重启就好。如果自动改失败了，手动改一下再重启。

**报错说找不到 ProtocolLib / 插件加载失败？**

ProtocolLib 现在是 FancyHelper 的**必需依赖**。请从 [SpigotMC](https://www.spigotmc.org/resources/protocollib.1997/) 下载对应你服务端版本的 ProtocolLib，放进 `plugins` 文件夹后重启。也可以先用 OP 权限执行 `/fancy lib install protocollib` 自动安装。

## 贡献

- [报告 Bug](https://github.com/baicaizhale/FancyHelper/issues/new?template=错误报告.md&labels=bug)
- [请求功能](https://github.com/baicaizhale/FancyHelper/issues/new?template=功能请求.md&labels=enhancement)
- [提问](https://github.com/baicaizhale/FancyHelper/issues/new?template=询问问题.md&labels=question)
- PR 欢迎！从下方构建说明编译后提交即可。
- 仓库结构与开发指引见 [AGENT.md](AGENT.md)。

## 支持

- [GitHub Issues](https://github.com/baicaizhale/FancyHelper/issues)

## 构建

```bash
git clone https://github.com/baicaizhale/FancyHelper.git
cd FancyHelper
mvn clean package
```

需要 Java 17 + Maven。

## 赞助我们

为铸 FancyHelper，吾等焚膏继晷，兀兀穷年，耗尽心血。若此物有幸助君一臂之力，不知可否邀君共饮一杯薄酒，或赐一盏清茶之资？

**baicaizhale**![baicaizhale](./pic/Sponsor-baicaizhale.webp)

**zip8919**![zip8919](./pic/Sponsor-zip8919.webp)

## Star History

[![Star History Chart](https://api.star-history.com/chart?repos=baicaizhale/FancyHelper&type=date&legend=top-left&sealed_token=_NX-rNtDbsOEsVGrC77T7VKWnRcJrq2S82jgfb5vnWQdFnr33-oTlSejNKRgSFFyN8X4CtZhFlIlfDQJHz0vb5sKu8GxBS6xtR8LgAS7kYcnqNR4BhwvnQ)](https://www.star-history.com/?repos=baicaizhale%2FFancyHelper&type=date&legend=top-left)

---

**© 2026 baicaizhale. Licensed under GNU General Public License v3.0.**
