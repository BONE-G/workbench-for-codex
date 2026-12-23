package local.androidstudio.codexchat

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.VcsDataKeys
import com.intellij.openapi.wm.ToolWindowManager

abstract class CodexEditorAction(
    private val actionName: String,
    private val prompt: String,
    private val selection: Boolean = false,
    private val mode: ChatMode? = null,
) : DumbAwareAction() {
    init { templatePresentation.setText { workbenchActionName("action.Local.CodexChat.$actionName.text") } }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(event: AnActionEvent) {
        event.presentation.text = workbenchActionName("action.Local.CodexChat.$actionName.text")
        val file = event.getData(CommonDataKeys.VIRTUAL_FILE)
        val editor = event.getData(CommonDataKeys.EDITOR)
        event.presentation.isEnabled = event.project != null && file?.isInLocalFileSystem == true &&
            (!selection || editor?.selectionModel?.hasSelection() == true)
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val file = event.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        val editor = event.getData(CommonDataKeys.EDITOR)
        val range = editor?.selectionModel
        val text = range?.selectedText
        val attachment = if (editor != null && range != null && !text.isNullOrEmpty() && (selection || prompt.isNotBlank())) {
            val begin = editor.document.getLineNumber(range.selectionStart) + 1
            val end = editor.document.getLineNumber((range.selectionEnd - 1).coerceAtLeast(range.selectionStart)) + 1
            Attachment(pathLabel(project, file.path), file.path, file, text, "$begin–$end")
        } else {
            attachFile(project, file)
        }
        openChat(project) { it.prepare(ui(prompt), attachment, mode) }
    }
}

class CodexEditorGroup : DefaultActionGroup() {
    init { templatePresentation.setText { ui(WORKBENCH_NAME) } }

    override fun update(event: AnActionEvent) { event.presentation.text = ui(WORKBENCH_NAME) }
}

class AttachFileAction : CodexEditorAction("AttachFile", "")
class AttachSelectionAction : CodexEditorAction("AttachSelection", "", selection = true)
class ExplainAction : CodexEditorAction("Explain", "解释这段代码的用途、主要流程和相关调用关系。", mode = ChatMode.CHAT)
class FixAction : CodexEditorAction("Fix", "定位这段代码的问题，修复后运行相关验证。", mode = ChatMode.AGENT)
class RefactorAction : CodexEditorAction("Refactor", "重构这段代码以提高可读性，保留原有功能并验证。", mode = ChatMode.AGENT)
class GenerateAction : CodexEditorAction("Generate", "在当前文件生成以下功能：", mode = ChatMode.AGENT)
class NextEditAction : CodexEditorAction("NextEdit", "根据当前代码和已有改动，建议下一处最值得修改的位置。给出原因和可替换的代码块。", mode = ChatMode.CHAT)
class DocumentAction : CodexEditorAction("Document", "按项目现有风格为这段代码补齐文档注释。", mode = ChatMode.AGENT)
class TestsAction : CodexEditorAction("Tests", "参考项目现有测试，给这段代码补充单元测试并运行。", mode = ChatMode.AGENT)

class CommitMessageAction : DumbAwareAction() {
    init { templatePresentation.setText { workbenchActionName("action.Local.CodexChat.CommitMessage.text") } }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(event: AnActionEvent) {
        event.presentation.text = workbenchActionName("action.Local.CodexChat.CommitMessage.text")
        event.presentation.isEnabled = event.project?.basePath != null
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val selection = event.getData(VcsDataKeys.CHANGES).orEmpty().mapNotNull { it.virtualFile }
        val selectedPaths = if (selection.isEmpty()) "" else selection.joinToString("\n", ui("\n所选文件：\n")) { pathLabel(project, it.path) }
        openChat(project) { panel ->
            panel.prepare(ui("阅读 Git 差异，生成一条符合当前项目提交风格的提交说明。只输出提交说明。") + selectedPaths,
                preferredMode = ChatMode.CHAT)
        }
    }
}

private fun openChat(project: Project, action: (ChatPanel) -> Unit) {
    val window = ToolWindowManager.getInstance(project).getToolWindow("Codex Chat") ?: return
    window.activate({
        project.getService(ChatWorkspace::class.java).active.view?.let(action)
    })
}
