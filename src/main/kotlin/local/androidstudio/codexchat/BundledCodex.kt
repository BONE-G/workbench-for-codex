package local.androidstudio.codexchat

import com.intellij.openapi.util.text.StringUtil
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.TimeUnit

private val ideDirectory = Regex("""([A-Za-z][A-Za-z0-9_-]*?)(20\d\d\.\d+(?:\.\d+)*)""")
private val agentVersion = Regex("""\d+(?:\.\d+)+(?:-[A-Za-z0-9.-]+)?""")

// 独立 CLI 优先。只有自动查找未命中才访问代理缓存和桌面版，不改写手动配置。
internal fun bundledCodex(systemDir: Path, windows: Boolean, mac: Boolean, arm: Boolean, desktop: () -> Path?): Path? {
    val platform = if (arm) "arm64" else "x64"
    val arch = if (arm) "aarch64" else "x86_64"
    val vendorPath = when {
        windows -> "codex-win32-$platform/vendor/$arch-pc-windows-msvc/bin/codex.exe"
        mac -> "codex-darwin-$platform/vendor/$arch-apple-darwin/bin/codex"
        else -> return null
    }

    fun agentIn(ide: Path): Path? {
        val versions = ide.resolve("acp-agents/codex-acp")
        for (version in versionDirectories(versions, agentVersion)) {
            val modules = version.resolve("node_modules/@openai")
            for (root in listOf(modules, modules.resolve("codex/node_modules/@openai"))) {
                val file = root.resolve(vendorPath)
                if (codexExecutable(file, windows)) return file
            }
        }
        return null
    }

    agentIn(systemDir)?.let { return it }
    desktop()?.takeIf { codexExecutable(it, windows) }?.let { return it }

    // IDE 升级会更换 system 目录。只看同产品、同级、版本更低的正式目录，不递归扫描其他项目或备份。
    val parent = systemDir.parent ?: return null
    val name = systemDir.fileName.toString()
    val product = ideDirectory.matchEntire(name)?.groupValues?.get(1) ?: return null
    for (older in versionDirectories(parent, ideDirectory)) {
        val candidate = older.fileName.toString()
        if (ideDirectory.matchEntire(candidate)?.groupValues?.get(1) != product ||
            StringUtil.naturalCompare(candidate, name) >= 0) continue
        agentIn(older)?.let { return it }
    }
    return null
}

private fun versionDirectories(parent: Path, pattern: Regex): List<Path> {
    if (!Files.isDirectory(parent)) return emptyList()
    return runCatching {
        Files.list(parent).use { entries ->
            entries.filter { pattern.matches(it.fileName.toString()) && Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }
                .sorted { a, b -> StringUtil.naturalCompare(b.fileName.toString(), a.fileName.toString()) }.toList()
        }
    }.getOrDefault(emptyList())
}

internal fun macDesktopCodex(applications: List<Path>): Path? {
    for (apps in applications) {
        for (app in listOf("ChatGPT.app", "Codex.app")) {
            val resources = apps.resolve("$app/Contents/Resources")
            for (name in listOf("codex-cli/bin/codex", "codex-cli/CodexCLI.app/Contents/MacOS/codex", "codex")) {
                val file = resources.resolve(name)
                if (codexExecutable(file, false)) return file
            }
        }
    }
    return null
}

private const val DESKTOP_FAMILY = "OpenAI.Codex_2p2nqsd0c76g0"
private var desktopCli: Path? = null

// WindowsApps 目录包含版本号，升级后会变化。只向系统查询当前用户已注册的官方包。
@Synchronized
internal fun windowsDesktopCodex(): Path? {
    desktopCli?.takeIf { codexExecutable(it, true) }?.let { return it }
    val local = System.getenv("LOCALAPPDATA") ?: return null
    if (!Files.isDirectory(Path.of(local, "Microsoft/WindowsApps", DESKTOP_FAMILY))) return null
    val root = System.getenv("SystemRoot") ?: return null
    val shell = Path.of(root, "System32/WindowsPowerShell/v1.0/powershell.exe")
    if (!shell.isAbsolute || !Files.isRegularFile(shell)) return null
    val query = "[Console]::OutputEncoding=[Text.Encoding]::UTF8; " +
        "(Get-AppxPackage -Name OpenAI.Codex | Where-Object PackageFamilyName -eq '$DESKTOP_FAMILY').InstallLocation"
    try {
        val builder = ProcessBuilder(shell.toString(), "-NoLogo", "-NoProfile", "-NonInteractive", "-WindowStyle",
            "Hidden", "-Command", query).directory(shell.parent.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD)
        builder.environment()["PSModulePath"] = shell.parent.resolve("Modules").toString()
        val process = builder.start()
        val location = try {
            process.outputStream.close()
            if (!process.waitFor(4, TimeUnit.SECONDS) || process.exitValue() != 0) return null
            process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readLine() } ?: return null
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
        val file = windowsPackageCodex(location)
        desktopCli = file
        return file
    } catch (_: IOException) {
        return null
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        return null
    }
}

internal fun windowsPackageCodex(location: String): Path? {
    val dir = runCatching { Path.of(location.trim().removePrefix("\uFEFF")).normalize() }.getOrNull() ?: return null
    if (!dir.isAbsolute || !dir.parent?.fileName.toString().equals("WindowsApps", true)) return null
    if (!Regex("""OpenAI\.Codex_[\d.]+_(x64|arm64)__2p2nqsd0c76g0""", RegexOption.IGNORE_CASE)
            .matches(dir.fileName.toString())) return null
    val resources = dir.resolve("app/resources")
    return listOf(resources.resolve("codex.exe"), resources.resolve("codex-cli/bin/codex.exe"))
        .firstOrNull { codexExecutable(it, true) }
}
