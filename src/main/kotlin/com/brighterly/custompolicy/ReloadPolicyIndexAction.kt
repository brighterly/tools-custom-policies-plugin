package com.brighterly.custompolicy

import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.ui.DialogBuilder
import javax.swing.JScrollPane
import javax.swing.JTextArea

/**
 * Action: "Reload Policy Index"
 *
 * Runs the policy index build on a background thread to avoid coroutine
 * cancellation issues in IntelliJ 2024+ when PhpIndex is called on the EDT.
 */
class ReloadPolicyIndexAction : AnAction(
    "Reload Policy Index",
    "Force-refresh the policy index and show diagnostic info",
    AllIcons.Actions.Refresh
) {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return

        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project, "Building Policy Index...", false
        ) {
            override fun run(indicator: ProgressIndicator) {
                indicator.text = "Refreshing policy index..."
                PolicyIndexLoader.refresh(project)

                indicator.text = "Resolving policies from PHP source..."
                val psiIndex = PsiPolicyResolver.resolve(project)
                val diagnostic = PsiPolicyResolver.lastDiagnostic

                val summary = buildSummary(psiIndex, diagnostic)

                // Show results on EDT
                ApplicationManager.getApplication().invokeLater {
                    showDiagnosticDialog(project, summary, psiIndex)
                }
            }
        })
    }

    private fun buildSummary(psiIndex: PolicyIndex, diagnostic: String): String = buildString {
        appendLine("=== Policy Index Summary ===")
        appendLine("Policy maps: ${psiIndex.policyMaps.size}")
        appendLine("Policies: ${psiIndex.policies.size}")
        appendLine("Route files: ${psiIndex.routeFiles.size}")
        appendLine()

        if (psiIndex.policyMaps.isEmpty()) {
            appendLine("WARNING: No policy maps found!")
            appendLine("The plugin cannot resolve ->can() calls without policy maps.")
            appendLine()
        }

        psiIndex.policyMaps.forEach { (fqn, mapInfo) ->
            appendLine("Map: $fqn")
            appendLine("  Namespace: ${mapInfo.namespace}")
            appendLine("  Bindings (${mapInfo.bindings.size}):")
            mapInfo.bindings.forEach { (name, policy) -> appendLine("    $name -> $policy") }
        }

        appendLine()
        psiIndex.routeFiles.forEach { (route, map) ->
            appendLine("Route: $route -> $map")
        }

        appendLine()
        psiIndex.policies.forEach { (fqn, info) ->
            appendLine("Policy: $fqn")
            appendLine("  Model: ${info.modelClass}")
            appendLine("  Abilities: ${info.abilities}")
        }

        appendLine()
        appendLine("=== Detailed Diagnostic Log ===")
        appendLine()
        append(diagnostic)
    }

    private fun showDiagnosticDialog(project: com.intellij.openapi.project.Project, summary: String, psiIndex: PolicyIndex) {
        val textArea = JTextArea(summary).apply {
            isEditable = false
            font = java.awt.Font("Monospaced", java.awt.Font.PLAIN, 12)
            caretPosition = 0
        }
        val scrollPane = JScrollPane(textArea).apply {
            preferredSize = java.awt.Dimension(800, 600)
        }

        DialogBuilder(project).apply {
            setTitle("Policy Index Diagnostic")
            setCenterPanel(scrollPane)
            addOkAction()
            show()
        }

        val (title, content) = if (psiIndex.policyMaps.isNotEmpty()) {
            "Policy index active (PSI)" to
                "Resolved ${psiIndex.policyMaps.size} policy map(s), ${psiIndex.policies.size} policies, ${psiIndex.routeFiles.size} route files."
        } else {
            "Policy index EMPTY" to "No policy maps found. Check diagnostic output for details."
        }

        NotificationGroupManager.getInstance()
            .getNotificationGroup("Policy Navigator")
            .createNotification(title, content, NotificationType.INFORMATION)
            .notify(project)
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
}
