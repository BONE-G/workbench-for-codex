package local.androidstudio.codexchat

import com.intellij.ide.plugins.CannotUnloadPluginException
import com.intellij.ide.plugins.DynamicPluginListener
import com.intellij.ide.plugins.IdeaPluginDescriptor
import com.intellij.ide.plugins.PluginEnabler
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.ProjectManager

class WorkbenchPluginLifecycle : DynamicPluginListener {
    override fun checkUnloadPlugin(pluginDescriptor: IdeaPluginDescriptor) {
        if (pluginDescriptor.pluginId.idString != WORKBENCH_ID) return
        // 升级时只看已经打开的会话，不为检查创建服务或启动 CLI。
        for (project in ProjectManager.getInstance().openProjects) {
            if (project.isDisposed) continue
            val session = project.getServiceIfCreated(ChatSession::class.java)
            val commits = project.getServiceIfCreated(CommitMessageGenerator::class.java)
            if (session?.preventsUnload == true || commits?.generating == true) {
                throw CannotUnloadPluginException(ui("工作台中有未完成的任务或未发送的内容，请稍后更新。"))
            }
        }
    }

    override fun pluginLoaded(pluginDescriptor: IdeaPluginDescriptor) {
        if (pluginDescriptor.pluginId.idString != WORKBENCH_ID ||
            pluginDescriptor.pluginClassLoader !== javaClass.classLoader) return
        // 263 在加载新包前就把未启用的描述符交给设置同步。仅在动态加载后通知 IDE 当前状态。
        val app = ApplicationManager.getApplication()
        if (app.isHeadlessEnvironment || ApplicationInfo.getInstance().build.baselineVersion != 263) return
        app.invokeLater {
            if (app.isDisposed || !pluginDescriptor.isEnabled ||
                pluginDescriptor.pluginClassLoader !== javaClass.classLoader) return@invokeLater
            val enabler = PluginEnabler.getInstance()
            // 如果用户在回调执行前禁用了工作台，保留该选择。
            if (enabler.isDisabled(pluginDescriptor.pluginId)) return@invokeLater
            enabler.enable(listOf(pluginDescriptor))
        }
    }

    private companion object {
        const val WORKBENCH_ID = "local.androidstudio.codexchat"
    }
}
