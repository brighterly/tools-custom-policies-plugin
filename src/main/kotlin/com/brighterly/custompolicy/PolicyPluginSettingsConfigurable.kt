package com.brighterly.custompolicy

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.project.Project
import com.intellij.ui.dsl.builder.*
import javax.swing.JComponent
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/**
 * Settings page shown under Settings → Tools → Custom Policy Navigator.
 *
 * Allows configuring the path to the policy-index.json fallback file.
 */
class PolicyPluginSettingsConfigurable(private val project: Project) : Configurable {

    private var fieldJsonPath = ""

    override fun getDisplayName(): String = "Custom Policy Navigator"

    override fun createComponent(): JComponent {
        reset()
        return panel {
            group("JSON Fallback") {
                row {
                    comment(
                        "Used only when PSI resolution finds nothing (e.g. at startup before the IDE finishes indexing). " +
                            "Generate with <code>php artisan policies:index</code>."
                    )
                }

                row("Index file path:") {
                    textField()
                        .align(AlignX.FILL)
                        .applyToComponent {
                            text = fieldJsonPath
                            toolTipText = "Path to policy-index.json relative to the project root"
                            trackChanges { fieldJsonPath = text }
                        }
                }

                row {
                    button("Reset JSON Cache") {
                        PolicyIndexLoader.refresh(project)
                        NotificationGroupManager.getInstance()
                            .getNotificationGroup("Policy Navigator")
                            .createNotification(
                                "JSON cache reset",
                                "Will reload from: ${PolicyPluginSettings.getInstance(project).policyIndexPath}",
                                NotificationType.INFORMATION
                            )
                            .notify(project)
                    }
                    comment("Forces a re-read of the JSON file on next access.")
                }
            }
        }
    }

    override fun isModified(): Boolean =
        fieldJsonPath != PolicyPluginSettings.getInstance(project).policyIndexPath

    override fun apply() {
        PolicyPluginSettings.getInstance(project).policyIndexPath = fieldJsonPath
        PolicyIndexLoader.refresh(project)
    }

    override fun reset() {
        fieldJsonPath = PolicyPluginSettings.getInstance(project).policyIndexPath
    }

    // ---------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------

    /** Attaches a DocumentListener that calls [onChange] on every text change. */
    private fun javax.swing.text.JTextComponent.trackChanges(onChange: () -> Unit) {
        document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?)  { onChange() }
            override fun removeUpdate(e: DocumentEvent?)  { onChange() }
            override fun changedUpdate(e: DocumentEvent?) { onChange() }
        })
    }
}
