package com.brighterly.custompolicy

import com.intellij.codeInsight.completion.*
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.patterns.PlatformPatterns
import com.jetbrains.php.PhpIndex
import com.intellij.util.ProcessingContext
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import com.jetbrains.php.PhpIcons
import com.jetbrains.php.lang.psi.elements.ArrayCreationExpression
import com.jetbrains.php.lang.psi.elements.ArrayHashElement
import com.jetbrains.php.lang.psi.elements.ClassConstantReference
import com.jetbrains.php.lang.psi.elements.MethodReference
import com.jetbrains.php.lang.psi.elements.PhpClass
import com.jetbrains.php.lang.psi.elements.PhpReference
import com.jetbrains.php.lang.psi.elements.StringLiteralExpression

/**
 * Provides autocomplete for ability names and binding names inside ->can() calls.
 *
 * Completion is scoped to the current file's route group so that e.g.
 * "booking" in routes/customer_api.php suggests Customer abilities,
 * while in routes/tutor.php it suggests Tutor abilities.
 */
class CustomPolicyCompletionContributor : CompletionContributor() {
    init {
        extend(
            CompletionType.BASIC,
            PlatformPatterns.psiElement(),
            CustomPolicyCompletionProvider()
        )
    }
}

class CustomPolicyCompletionProvider : CompletionProvider<CompletionParameters>() {
    override fun addCompletions(
        parameters: CompletionParameters,
        context: ProcessingContext,
        result: CompletionResultSet
    ) {
        val position = parameters.position
        val parent = position.parent

        // PSI: leaf -> StringLiteralExpression -> ParameterList -> MethodReference
        if (parent !is StringLiteralExpression) return

        val project = position.project
        val relativeFilePath = getRelativePath(parameters, project)

        // Case A: string lives inside an array literal — ->can('ability', ['binding', ...])
        // Suggest bindings for any string element of that array.
        val enclosingArray = PsiTreeUtil.getParentOfType(parent, ArrayCreationExpression::class.java)
        if (enclosingArray != null) {
            val arrayCall = enclosingArray.parent?.parent as? MethodReference
            if (arrayCall?.name == "can" && arrayCall.parameters.getOrNull(1) === enclosingArray) {
                addBindingCompletions(relativeFilePath, project, result)
                return
            }
        }

        val methodCall = parent.parent?.parent as? MethodReference ?: return
        if (methodCall.name != "can") return

        val params = methodCall.parameters
        val paramIndex = params.indexOf(parent)

        when (paramIndex) {
            0 -> {
                // First param: suggest ability names, scoped to the subject in param 2.
                // The subject can be a binding string ('booking'), a ::class constant,
                // or an array literal whose first element is the subject (Route::can form).
                val param1 = params.getOrNull(1)
                val subject: PsiElement? =
                    if (param1 is ArrayCreationExpression) firstArrayElement(param1) else param1
                when {
                    subject is StringLiteralExpression -> {
                        val bindingName = subject.contents.takeIf { it.isNotBlank() } ?: return
                        addAbilityCompletions(relativeFilePath, bindingName, project, result)
                    }
                    subject is ClassConstantReference && subject.name == "class" -> {
                        val modelFqn = resolveClassRefFqn(subject, project) ?: return
                        addAbilityCompletionsForModel(relativeFilePath, modelFqn, project, result)
                    }
                }
            }
            1 -> {
                // Second param: suggest binding names available in this file's route group
                addBindingCompletions(relativeFilePath, project, result)
            }
        }
    }

    /**
     * Returns the first value element of an array literal — supports sequential and keyed
     * arrays. Used to resolve the policy subject in Route::can('ability', ['binding', ...]).
     */
    private fun firstArrayElement(arr: ArrayCreationExpression): PsiElement? {
        for (child in arr.children) {
            val candidate: PsiElement? = when (child) {
                is ArrayHashElement -> child.value
                is StringLiteralExpression, is ClassConstantReference -> child
                else -> PsiTreeUtil.findChildOfAnyType(
                    child,
                    StringLiteralExpression::class.java,
                    ClassConstantReference::class.java,
                )
            }
            if (candidate != null) return candidate
        }
        return null
    }

    private fun getRelativePath(parameters: CompletionParameters, project: Project): String {
        val virtualFile = parameters.originalFile.virtualFile ?: return ""
        val basePath = project.basePath ?: return ""
        return virtualFile.path.removePrefix("$basePath/")
    }

    private fun addAbilityCompletions(
        relativeFilePath: String,
        bindingName: String,
        project: Project,
        result: CompletionResultSet
    ) {
        val index = PolicyIndexLoader.load(project)
        val policyInfo = index.resolvePolicy(relativeFilePath, bindingName) ?: return
        addAbilitiesFromPolicy(policyInfo, result)
    }

    private fun addAbilityCompletionsForModel(
        relativeFilePath: String,
        modelFqn: String,
        project: Project,
        result: CompletionResultSet
    ) {
        val index = PolicyIndexLoader.load(project)
        val policyInfo = index.resolvePolicyForModel(relativeFilePath, modelFqn)
            ?: index.getPolicyForModel(modelFqn)
            ?: return
        addAbilitiesFromPolicy(policyInfo, result)
    }

    private fun addAbilitiesFromPolicy(policyInfo: PolicyInfo, result: CompletionResultSet) {
        policyInfo.abilities.forEach { ability ->
            result.addElement(
                LookupElementBuilder.create(ability)
                    .withIcon(PhpIcons.METHOD)
                    .withTypeText("Policy ability")
                    .withTailText(policyInfo.namespace?.let { " ($it)" } ?: "")
            )
        }
    }

    /**
     * Resolves a ::class constant reference to its fully-qualified class name.
     *
     * Handles all three writing styles:
     *   - `Booking::class`              — short name, resolved via `use` import by PhpStorm PSI
     *   - `App\Models\Booking::class`   — fully-qualified name inline
     *   - `\App\Models\Booking::class`  — fully-qualified with leading backslash
     */
    private fun resolveClassRefFqn(ref: ClassConstantReference, project: Project): String? {
        // Primary path: IDE resolves the reference through `use` imports and namespace context
        val phpRef = ref.classReference as? PhpReference
        val resolved = phpRef?.resolve()
        if (resolved is PhpClass) {
            val fqn = resolved.fqn ?: return null
            return if (fqn.startsWith("\\")) fqn else "\\$fqn"
        }

        val text = ref.classReference?.text ?: return null

        // FQN written inline (contains backslash) — normalize and return directly
        if (text.contains("\\")) {
            return if (text.startsWith("\\")) text else "\\$text"
        }

        // Short name fallback: look up via PhpIndex (reliable for model names which are unique)
        val phpIndex = PhpIndex.getInstance(project)
        return phpIndex.getClassesByName(text).firstOrNull()?.fqn?.let {
            if (it.startsWith("\\")) it else "\\$it"
        }
    }

    private fun addBindingCompletions(
        relativeFilePath: String,
        project: Project,
        result: CompletionResultSet
    ) {
        val index = PolicyIndexLoader.load(project)

        // Prefer bindings from the current file's route group
        val mapInfo = index.findMapForFile(relativeFilePath)
        val bindings: List<BindingCompletionItem> = if (mapInfo != null) {
            mapInfo.bindings.entries.map { (name, policyClass) ->
                BindingCompletionItem(name, policyClass, mapInfo.namespace)
            }
        } else {
            // No strict map match — pick the map whose namespace best matches the file path,
            // falling back to all bindings only when no namespace preference can be inferred
//            val preferredMap = index.policyMaps.values.firstOrNull { mi ->
//                mi.namespace != null && PolicyIndex.nsMatchesPath(mi.namespace, relativeFilePath)
//            }
//            preferredMap?.bindings?.entries?.map { (name, policyClass) ->
//                BindingCompletionItem(name, policyClass, preferredMap.namespace)
//            } ?: index.allBindings()
            emptyList()
        }

        bindings.forEach { item ->
            val policyInfo = index.policies[item.policyClass]
            val modelName = policyInfo?.modelClass?.split("\\")?.last() ?: ""
            result.addElement(
                LookupElementBuilder.create(item.bindingName)
                    .withIcon(AllIcons.Nodes.Class)
                    .withTypeText(modelName)
                    .withTailText(item.namespace?.let { " ($it)" } ?: "")
            )
        }
    }
}
