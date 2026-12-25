# Workbench for Codex

An independent, open-source tool window for running Codex in IntelliJ IDEA, WebStorm and Android Studio. It supports IntelliJ Platform builds 242 through 263.* (2024.2–2026.3). Switch between concurrent tasks in tabs, attach files, steer a running task, queue follow-ups, review or restore changes, and draft Git commit messages. The interface supports English and Simplified Chinese.

The plugin uses a local Codex CLI with app-server support. A standalone [Codex CLI](https://github.com/openai/codex) installation (`npm install -g @openai/codex`) works across IDE upgrades. On Windows and macOS the plugin can also use a compatible CLI from the desktop app or the IDE's Codex agent cache. Sign in to your provider, which may charge for model usage. The plugin asks for project permission before connecting. Inline completion is off by default. Read the [privacy notice](PRIVACY.md) before sharing code.

To build from source, use PowerShell 7 on Windows and point the command under [复测](#复测) at your Android Studio installation. The 0.7.9 build uses Android Studio 2026.3.1 with its bundled Java runtime and Kotlin 2.4.10 compiler. Pass the IntelliJ IDEA 2024.2 installation directory as `-PlatformHome` to compile against the oldest supported APIs. Tests require Git. With `codex.exe` on PATH, the additional integration checks use Node.js and a local test server. Omit `-Test` for packaging only. Install the ZIP from `build/` via **Settings → Plugins → Install Plugin from Disk**.

When upgrading from 0.7.1 or earlier, restart the IDE once. After that, the IDE can update an idle workbench in place. Finish running tasks and save any drafts before updating. The IDE manages plugin enablement and Backup and Sync.

## Codex 工作台

在 IntelliJ IDEA、WebStorm 和 Android Studio 中用 Codex 编码、规划和审阅改动。工作台通过本机 Codex app-server 连接你的 Codex 账号，也支持添加编辑器上下文、在运行中补充消息和处理审批。

## 安装

1. 在 IDE 中打开 **Settings → Plugins**。
2. 点击齿轮，选择 **Install Plugin from Disk**，选择 **codex-workbench-0.7.9.zip**。
3. 如 IDE 提示重启，请重启一次，再打开右侧 **Codex 工作台**。

从 0.7.1 或更早版本升级仍需重启一次。此后，工作台空闲时支持动态升级。插件启用状态和 **Backup and Sync** 均由 IDE 管理。有运行中的任务、待发送的消息、草稿或附件时，工作台会请求暂缓卸载。若 IDE 提示重启，请先完成任务并保存未发送的内容。

工作台按项目记住窗口的打开状态。关闭项目或退出 IDE 时，保持工作台打开，下次进入该项目就会自动显示并按原有授权恢复最近的对话。手动收起工作台后，下次保持收起。窗口的位置、大小和停靠方式仍由 Studio 管理。

空白工作台按需启动 Codex。收起窗口并空闲 2 分钟后，工作台会关闭该项目的聊天进程，保留输入框草稿和附件。任务运行、等待审批或消息排队时不会回收。重新展开会自动连接原对话。已启用的行内补全独立运行，连续 2 分钟未使用也会释放进程。

在 **Settings → Tools → Codex 工作台** 将可执行文件留空即可自动查找。Windows 和 macOS 依次检查 PATH 和常用安装位置、当前 IDE 的 Codex 代理、桌面应用内置的 CLI、同一 IDE 的旧版代理缓存。Windows 支持 npm 原生程序和 WinGet 链接，macOS 支持 Homebrew。手动指定的路径失效时，请重新选择或清空路径，再点击 **重试**。

推荐用 `npm install -g @openai/codex` 独立安装一次，多个 IDE 和新版 IDE 可以共用。插件不会自动安装软件。首次打开可先选择模型和推理强度，不会发送消息。已有 Codex 登录由 CLI 读取。需要登录时，在聊天的 **⋯** 菜单选择 **使用 ChatGPT 登录**，在浏览器中完成登录。

使用前请阅读[隐私说明](PRIVACY.md)。插件免费，模型服务可能按提供方的规则收费。

插件支持 IntelliJ 平台 242 至 263.*，对应 WebStorm 和 IntelliJ IDEA 2024.2 至 2026.3。Android Studio 请在 **Help → About**（macOS 为 **Android Studio → About Android Studio**）查看构建号，例如 Stingray 1 Canary 6 的 AI-263 属于支持范围。

## 工作台字体

打开 **Settings → Tools → Codex 工作台 → 工作台字体**。默认选择 **跟随系统设置**，沿用当前 IDE 的界面字体。选择 **自定义** 可预览字体和字号（10–32，初始值 16）。点击 **应用** 后，已打开的工作台会立即更新，编辑器和其他插件的字体保持原样。切回跟随模式后仍保留上次的自定义选择。

聊天正文、代码块、长路径和表格内容随窗口宽度换行。点击回复右上角的复制按钮可复制整条消息的原文，也可以选中需要的代码单独复制。

## 回答 Codex 的问题

Codex 在对话中提问时，点击选项行或填写自己的答案。答完所有问题后，在答案输入框按 **Enter** 或点击 **发送答案**，即可把答案插入当前轮。输入法正在选字时，先确认候选字，再按 **Enter** 发送。聊天输入框里的草稿和附件会保留。问题被后续消息推到上方时，点击 **查看待答问题** 即可返回。

如果本轮已正常结束，在答案输入框按 **Enter** 或点击 **回复并继续**，即可在同一对话开启下一轮。已回答的问题和更早轮次中的列表只供查看。

## 下一条消息预测

工作台在本轮成功结束、输入框为空且没有排队消息时，根据本轮对话显示一条灰色建议。按 **Tab** 或点击 **Tab** 按钮把建议填入草稿，编辑后按 Enter 发送。按 Esc、直接输入或添加附件即可忽略。建议不会自动发送、插入当前轮或加入队列。

在 **Settings → Tools → Codex 工作台 → 下一条消息预测** 中可选择以下模式。

- **仅本地建议** 为默认值。工作台从本轮回复中找出仍失败的测试或待验证的场景，必要时参考本轮改动的文件名。例如回复提到“尚未在真机上验证横竖屏切换”，可建议“在真机上验证一下横竖屏切换。”没有明确的下一步时保持空白，不额外调用模型。
- **使用当前模型** 会按本轮最近一次提问的语言和语气预测下一句，每轮最多额外请求一次，可能增加用量。模型判断无需追问时保留空白。请求失败或返回格式异常时使用本地建议。
- **关闭** 会停止预测并清除未采纳的建议，保留已输入的草稿。

## 任务操作

点击 **＋** 新建任务后，可以直接选择修改当前文件、制定计划、解释当前文件或审阅 Git 改动。输入框提示会随任务模式更新。

工作台顶部只显示一行最近使用的任务，紫色下划线标出当前任务。窗口变窄时优先保留当前任务。点击数字展开任务列表，聊天区会暂时变暗。输入关键词搜索本项目已打开的任务，用 ↑ / ↓ 选择，Enter 切换，按 Esc 或点击列表外的暗区收起。点击时钟查看本项目的完整历史。将鼠标停在底部状态文字上可查看账号连接信息。

蓝点表示正在运行或载入，橙点表示待回答或审批，绿点表示后台已完成但还未查看，红点表示需要处理，紫点表示草稿，灰点表示空闲。数字旁的橙点提醒你有后台任务等待确认。各任务分别保留输入、附件、队列和审批，切走后继续运行。多个任务共用本项目的 Codex 连接和工作目录，建议避免同时修改同一文件。

悬停查看完整标题，双击已有会话的标签可以重命名，Enter 保存，Esc 取消。将鼠标移到标签上点击 **×** 或用中键关闭空闲标签，历史记录仍会保留。运行中、等待审批或有未发送内容的任务不能关闭。草稿只保留在当前 IDE 会话中，重启后工作台只尝试恢复上次选中的对话。

| 操作 | 用法 |
| --- | --- |
| 发起请求 | 空闲时按 Enter，聊天区马上显示消息和发送状态。Shift+Enter 换行。 |
| 运行中插入消息 | 编码轮次运行时，按 Ctrl+Enter、按住 Ctrl 点击发送，或在队列中点 **插入本轮**。文字和附件会立即显示，即使正在自动压缩上下文也能看到。收到回执后原位更新，不用重复发送。专用代码审阅和手动压缩期间可排队。 |
| 运行中排队 | Enter 加入队列，上一轮结束后按顺序发送。可以在队列里直接点 **插入本轮**，也可编辑或移除。Codex 确认插入后才会从队列移除这条消息。主动停止时，待发队列会暂停，空闲时新写的消息仍可直接发送。 |
| 添加当前文件 | 点输入框内 **＋** 右侧的文件图标，或输入 `@current` 后选择。 |
| 添加其他上下文 | 点输入框内的 **＋**，搜索文件名或路径，也可以直接选最近文件。菜单提供文件和目录、技能、图片、当前选区，以及文件和目录页里的 Git 改动。支持方向键和 Enter。`@` 和 `@git` 也可从输入框快速引用文件。 |
| 图文和音频输入 | 截图后在输入框按 `Ctrl+V`，或点 **＋ → 粘贴截图**。也可拖入本地文件，或通过 **＋** 选择图片和音频。输入框上方显示图片缩略图，悬停查看名称，点击打开原图，点缩略图右上角的 **×** 移除。发送时仍使用原图。选中支持音频的模型后，可将本地音频与文字、图片一起发送。 |
| 查看文件状态 | 最近文件、搜索结果和已添加的标签显示 Git 状态，例如 `M` 已修改、`A` 已添加、`?` 未跟踪。 |
| 回看附件 | 单击已发送消息下方的 **附件** 展开文件、图片和技能清单。 |
| 撰写长任务 | 点击输入框右上角的展开按钮，扩大输入区域。 |
| 审批 | **手动审批**在输入框上方显示待处理请求。**自动审批**在聊天中显示审核结果。默认是工作区权限和手动审批。 |
| 停止 | 点击 **停止**。可以继续发送未发出的队列消息，也可以先编辑。 |

问答和计划默认为只读。编码模式支持工作区、自动审批、只读和完整访问。输入框内可设置 Fast 和审批方式，右侧的纸飞机用于发送。输入框下方可切换任务模式、模型和推理强度。打开 **Settings → Tools → Codex 工作台 → 语言**，可选跟随 Studio、简体中文或 English，点击 **应用** 立即刷新界面。连续的终端命令合并为一条可展开记录，选中其中一条命令可查看完整命令和运行输出。编辑器选区和未保存内容会随附件发送。

工作台按项目记住在菜单中选择的任务模式、审批方式、模型、推理强度和 Fast 开关。切到暂不支持某项能力的模型时，原偏好会保留。审批方式只保存在本机 IDE，确认过的完整访问在该项目下次打开时仍有效，可随时改回手动审批。单次命令的批准不会变成长期授权。

在 Windows 上，插件为自己启动的 Codex 优先启用系统支持的 MXC 沙箱。Codex 继续应用现有的工作区权限和审批策略。

## 其他入口

- **历史**按项目根目录匹配最近 75 条未归档任务。首次打开时优先显示本地索引，后台核对记录。点右上角刷新可重新核对。输入关键词筛选标题，单击任务或用上下方向键选中后按 Enter 打开。已打开的任务会切回原标签。按 Esc 或点左上角的返回箭头可回到原对话。
- 其他窗口占用对话时，工作台会以只读方式显示已保存的消息。在输入框内点 **重试连接** 可刷新记录并重新尝试连接原对话，也可以点 **在新分支中继续** 保留原对话并创建独立分支。草稿和附件会保留，需手动发送。
- 历史回复在独立线程中排版。回复和表格中的相对路径从当前项目根目录解析。相邻链接指向同一本地文件的同一位置时，只显示一个入口，优先保留图片说明。表格中的不同单元格和列表中的不同条目各自保留链接。点击图片标题或文件链接可预览项目内的文件，点击 ZIP 链接会在系统文件管理器中定位已有的压缩包。链接带有 `:行号`、`:行号:列号` 或 `#L行号` 时会直接定位到对应代码。菜单提供创建分支、重命名和归档。
- 右键编辑器可以加入整份文件或选区，也可以准备解释、修复、重构、生成代码、测试和文档注释的请求。
- `/plan` 切换计划模式，`/review` 审阅未提交的 Git 改动，`/compact` 压缩上下文，`/skills` 加入技能，`/mcp` 显示 MCP 连接。
- 每轮改动以可折叠的卡片留在消息流中。点击文件名查看当前工作区差异，点击 **恢复…** 可在本轮补丁可用时对照修改前后并选择差异块。新建和重命名等结构性变更按整个文件恢复。Git 会先校验所选补丁。
- 已删除或随后被清理的文件标为 **已移除**。点击文件名查看该文件的历史补丁。涉及已移除文件的恢复按钮和 **还原本轮…** 会禁用，其他文件仍可单独恢复。
- 提交说明可以从版本控制菜单发起。
- 行内代码补全可在插件设置中开启。停下输入后，Codex 读取光标附近的代码并显示灰色建议，按 Tab 接受。工作台运行任务时暂停后台补全。
- 第一次在项目中使用 Codex 时会说明数据发送范围。聊天菜单里的 **项目数据授权** 可撤回授权，**清理旧的本地截图** 可删除本次 IDE 启动前保存的剪贴板截图。清理后相关历史预览可能失效。
- 插件对直接发送的上下文和提交信息生成使用常见凭据规则。该检查不能替代代理的沙箱与工具权限，也不能识别所有秘密格式。行内补全另行授权，项目还必须处于受信任状态。

## 发布版本号

修订号和次版本号逢十进一，例如 `0.7.9 → 0.8.0`、`0.9.9 → 1.0.0`。发布前同步更新 `plugin.xml`、`CodexClient.kt`、`PRIVACY.md` 和本文件中的版本号。重复构建同一版本时保留原版本号。

## 复测

```powershell
.\build.ps1 -StudioHome 'D:\Android\Android Studio' -Test
```

默认使用上述 Studio 的平台库。发布时追加 `-PlatformHome` 指定 IntelliJ IDEA 2024.2 的安装目录，并用 Plugin Verifier 检查各目标 IDE。测试覆盖发送模式、下一条消息预测、附件、审批回执、停止、Git 补丁回滚，以及通过本机 Codex 验证的当前轮插入。真实 Codex 测试使用本地模型测试服务和临时配置。

动态升级需在独立的 IDE 配置里复测。启用插件状态同步，打开工作台并输入草稿，确认此时不能直接卸载。清空草稿后连续更新两次，检查工具窗口和提交按钮各只有一份、旧版类加载器已释放、同步完成后工作台处于启用状态。重启复核，再手动禁用并重启，检查用户的禁用选择仍然有效。

此版本支持同一项目聊天窗口中的一个活跃轮次。排队消息保存在当前 IDE 进程里。JetBrains 专属模型服务、跨文件的实时预测式编辑和产品专用入口仍有差异。

## License

Copyright © 2026 BONE-G. Workbench for Codex is licensed under the [GNU General Public License version 3 only](LICENSE) (`GPL-3.0-only`). It is provided without warranty to the extent permitted by law. The license covers this project. Codex, Android Studio and third-party services have their own terms.

[Source code](https://github.com/BONE-G/workbench-for-codex) · [Report an issue](https://github.com/BONE-G/workbench-for-codex/issues)
