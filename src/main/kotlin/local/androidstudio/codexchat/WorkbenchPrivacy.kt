package local.androidstudio.codexchat

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import java.util.Locale

internal const val PROJECT_DATA_CONSENT = "local.codexChat.projectDataConsent.v1"
internal const val INLINE_DATA_CONSENT = "local.codexChat.inlineDataConsent.v1"

internal fun canConnectCodex(project: Project): Boolean =
    !project.isDisposed && TrustedProjects.isProjectTrusted(project) &&
        PropertiesComponent.getInstance(project).getBoolean(PROJECT_DATA_CONSENT, false)

internal fun confirmCodexData(project: Project): Boolean {
    if (!TrustedProjects.isProjectTrusted(project)) {
        Messages.showWarningDialog(project, ui("此项目处于安全模式。信任项目后才可使用 Codex。"), ui("Codex 数据与隐私"))
        return false
    }
    if (canConnectCodex(project)) return true
    val answer = Messages.showYesNoDialog(project,
        ui("工作台通过本机 Codex 将指令、所选文件和附件等上下文交给配置的模型服务。运行中的代理也可按权限读取项目文件并使用已配置的工具。提交信息功能会发送选中的文件和差异摘要。允许在此项目使用 Codex？"),
        ui("Codex 数据与隐私"), ui("允许此项目"), ui("取消"), Messages.getQuestionIcon())
    if (answer != Messages.YES || project.isDisposed) return false
    PropertiesComponent.getInstance(project).setValue(PROJECT_DATA_CONSENT, true, false)
    return true
}

private val credentialFiles = setOf("auth.json", "credentials.json", "local.properties", "keystore.properties",
    "signing.properties", ".npmrc", ".pypirc", ".netrc", "_netrc", "id_rsa", "id_ed25519", "id_ecdsa")
private val credentialExtensions = setOf("pem", "key", "p12", "pfx", "jks", "keystore", "ppk")
private val credentialPattern = Regex(
    """-----BEGIN (?:[A-Z0-9]+ )*PRIVATE KEY-----|\b(?:sk-(?:proj-|live_)?[A-Za-z0-9_-]{24,}|gh[pousr]_[A-Za-z0-9]{22,}|github_pat_[A-Za-z0-9_]{20,}|AKIA[A-Z0-9]{16}|xox[baprs]-[A-Za-z0-9-]{16,}|AIza[A-Za-z0-9_-]{35})\b"""
)
private val credentialAssignment = Regex(
    """(?im)^[+\-\s]*(?:export\s+)?(?:["'])?(?:api[_-]?key|access[_-]?token|client[_-]?secret|password)(?:["'])?\s*[:=]\s*["'][^"'\r\n]{16,}["']"""
)

internal fun isSensitiveCodexPath(path: String): Boolean {
    val filename = path.substringAfterLast('/').substringAfterLast('\\').lowercase(Locale.ROOT)
    return filename in credentialFiles || filename.substringAfterLast('.', "") in credentialExtensions ||
        filename == ".env" || (filename.startsWith(".env.") && filename !in setOf(".env.example", ".env.sample", ".env.template"))
}

internal fun containsLikelyCredential(text: String): Boolean =
    credentialPattern.containsMatchIn(text) || credentialAssignment.containsMatchIn(text)
