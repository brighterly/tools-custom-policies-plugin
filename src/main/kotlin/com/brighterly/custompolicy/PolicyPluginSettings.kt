package com.brighterly.custompolicy

import com.intellij.openapi.components.*
import com.intellij.openapi.project.Project

/**
 * Persistent project-level settings for the Custom Policy Navigator plugin.
 * Stored in .idea/policyPlugin.xml (project-scoped, not committed to VCS by default).
 */
@State(
    name = "PolicyPluginSettings",
    storages = [Storage("policyPlugin.xml")]
)
@Service(Service.Level.PROJECT)
class PolicyPluginSettings : PersistentStateComponent<PolicyPluginSettings.State> {

    data class State(
        var policyIndexPath: String = DEFAULT_JSON_PATH,
    )

    private var myState = State()

    override fun getState(): State = myState
    override fun loadState(state: State) { myState = state }

    var policyIndexPath: String
        get() = myState.policyIndexPath
        set(value) { myState.policyIndexPath = value }

    companion object {
        const val DEFAULT_POLICIES_MAP_INTERFACE     = "\\App\\Policies\\Contracts\\PoliciesMap"
        const val DEFAULT_POLICIES_MAPPING_CONST     = "POLICIES_MAPPING"
        const val DEFAULT_ROUTE_SERVICE_PROVIDER_FQN = "\\App\\Providers\\RouteServiceProvider"
        const val DEFAULT_JSON_PATH                  = ".phpstorm-plugin/policy-index.json"

        fun getInstance(project: Project): PolicyPluginSettings =
            project.getService(PolicyPluginSettings::class.java)
    }
}
