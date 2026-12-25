# Workbench for Codex privacy notice

Version 0.7.9 · 2026-12-25 · Maintained by [BONE-G](https://github.com/BONE-G)

## Where data goes

Automatic CLI discovery checks local installation paths, desktop app bundles and the current and older versions of the same IDE. On Windows, it can use Windows PowerShell to query the installation path of the registered OpenAI.Codex package. Discovery does not download or install software.

The plugin connects to a locally installed Codex process in a trusted project after you grant project permission. The plugin has no developer-operated model relay or analytics endpoint. Codex may send requests to your configured model provider and use tools or MCP servers that you have configured. Their terms and retention settings apply. A local Codex process does not guarantee that the contents of your requests stay on this computer.

- When you open the workbench, it can check sign-in status, list models and resume the last conversation for the project. Codex handles authentication and conversation history.
- Chat, review and editing requests can include prompts, paths, editor selections, unsaved text, images, audio, skill references and file contents. Depending on permissions, the agent may read more files, execute commands, change files and use network services. Check the selected access mode before starting a task.
- Commit message generation passes the selected file names, a diff excerpt and the chosen prompt to Codex.
- When you submit answers to an asynchronous question, the plugin sends the question IDs, question text and your answers to Codex. Selecting an option alone sends nothing.
- Next message suggestions use local rules by default. These rules may use a filename from the current turn's change list and make no additional model requests. If you select **Use current model**, the plugin may send one additional request after a completed turn. It uses up to 800 characters of the latest sent message and 1,800 of the final reply in a temporary read-only thread. It does not append the change list, unsent drafts, attachments or earlier turns. Provider charges and retention terms may apply. Suggestions stay out of your conversation until you accept and send them. You can disable suggestions in **Settings → Tools → Codex Workbench**.
- Inline completion is disabled by default and requires a separate opt-in. When enabled in an authorized project, it can send a file name and code around the caret as you edit, up to 4,500 characters before and 1,600 after the caret.

Checks for common credential patterns and sensitive file names cover some inputs only. They cannot detect every secret or prevent independent tool access. Avoid sending secrets or data you may not share.

## Storage and controls

The IDE stores preferences, permission choices, prompt templates, window state, the most recently selected conversation ID and the IDE’s project location identifier. Access choices, including full access when selected, can persist across restarts for the project. You can change the access mode in the workbench. The workbench keeps the task list cache, draft text and queued messages in memory for the current IDE session. Tasks continue running when you switch tabs. Clipboard images may be copied into the IDE system directory under `codex-workbench/clipboard` for use in requests and history previews.

To stop new requests, stop any running work and revoke project data permission from the workbench menu. You can also disable inline completion under **Settings → Tools → Codex Workbench**. The workbench menu can remove clipboard copies from prior IDE sessions. Removing these images may break older previews. Revoking access does not erase data already sent. Use Codex and your provider's controls for stored conversations and provider data.

## Contact

For general questions, use [the project issue tracker](https://github.com/BONE-G/workbench-for-codex/issues). Issues are public. Never post private code, credentials, logs containing personal data or private screenshots there. For sensitive inquiries, use the private contact address on the publisher's Marketplace profile when available.

## 中文说明

回答 Codex 的异步问题时，点击提交按钮后才会发送问题编号、题目和答案。选择选项本身不会发送消息。

自动查找 CLI 时，插件检查本机安装路径、桌面应用以及当前和旧版同款 IDE 的代理缓存。在 Windows 上，插件可能通过系统自带的 PowerShell 查询已注册的 OpenAI.Codex 应用安装位置。查找过程不会下载或安装软件。

本插件在受信任的项目中获得授权后连接本机 Codex。打开工作台时可以查询登录状态、模型和最近对话。插件没有开发者运营的模型中转或统计服务。Codex 可将请求交给配置的模型提供方，并按权限访问文件、执行命令、联网或调用 MCP 等工具。各服务依照自己的规则处理和保存数据。

聊天、审阅和编辑可能发送指令、路径、选区、未保存文本、文件内容、图片、音频和技能引用。生成提交信息会使用所选文件名、差异片段和提示词。行内补全默认关闭，另行授权后可在编辑时发送文件名、光标前最多 4,500 个字符和后最多 1,600 个字符。常见凭据检查无法拦截所有秘密，也无法限制代理独立读取文件。

下一条消息预测默认在本地生成，可参考本轮变更列表中的文件名，不额外请求模型。手动选择 **使用当前模型** 后，每轮结束时最多额外请求一次，使用本轮最近一次已发送消息的末尾 800 个字符和最终回复的末尾 1,800 个字符。插件通过临时只读会话请求预测，不附加变更列表、未发送的草稿、附件或以往轮次。模型服务可能计费，并依其规则保留数据。采纳建议并发送后，消息才会出现在对话中。可在 **设置 → 工具 → Codex 工作台** 中关闭预测。

IDE 保存偏好、授权选择、提示词模板、窗口状态、最近选中的对话标识和 IDE 的项目位置标识。已选的完整访问可在重启后继续生效，可在工作台调整。工作台仅在当前 IDE 会话的内存中保留任务列表缓存、草稿文本和排队消息。切换标签后，原任务会继续运行。粘贴的截图副本可能留在 IDE 系统目录供历史预览。工作台菜单可以清理此前启动会话留下的截图，清理后相关预览可能失效。

停止正在运行的任务后，可从工作台菜单撤回项目数据授权，并在插件设置中关闭行内补全。撤回授权不会删除已发送的数据。历史记录和服务端数据请通过 Codex 和相应提供方管理。公开反馈请使用上面的项目问题跟踪页，避免附带任何隐私信息。
