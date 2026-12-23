package local.androidstudio.codexchat

import com.intellij.ide.plugins.CannotUnloadPluginException
import com.intellij.ide.plugins.DynamicPluginListener
import com.intellij.ide.plugins.IdeaPluginDescriptor
import com.intellij.openapi.project.ProjectManager

class WorkbenchPluginLifecycle : DynamicPluginListener {
    override fun checkUnloadPlugin(pluginDescriptor: IdeaPluginDescriptor) {
        if (pluginDescriptor.pluginId.idString != WORKBENCH_ID) return
        // 升级时只看已经打开的会话，不为检查创建服务或启动 CLI。
        for (project in ProjectManager.getInstance().openProjects) {
            if (project.isDisposed) continue
            val workspace = project.getServiceIfCreated(ChatWorkspace::class.java)
            val commits = project.getServiceIfCreated(CommitMessageGenerator::class.java)
            if (workspace?.preventsUnload == true || commits?.generating == true) {
                throw CannotUnloadPluginException(ui("工作台中有未完成的任务或未发送的内容，请稍后更新。"))
            }
        }
    }

    private companion object {
        const val WORKBENCH_ID = "local.androidstudio.codexchat"
    }
}
