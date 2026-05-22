package com.brighterly.custompolicy

import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import com.jetbrains.php.PhpIndex
import com.jetbrains.php.lang.psi.elements.ArrayCreationExpression
import com.jetbrains.php.lang.psi.elements.ArrayHashElement
import com.jetbrains.php.lang.psi.elements.ClassConstantReference
import com.jetbrains.php.lang.psi.elements.MethodReference
import com.jetbrains.php.lang.psi.elements.PhpClass
import com.jetbrains.php.lang.psi.elements.PhpReference
import com.jetbrains.php.lang.psi.elements.StringLiteralExpression
import org.jetbrains.builtInWebServer.findIndexFile

/**
 * Handles Cmd+Click on the ability string inside ->can('ability', subject),
 * navigating to the corresponding policy method declaration.
 *
 * The second argument (subject) can be written in two forms:
 *   - String binding name : ->can('update', 'booking')
 *   - Model ::class       : ->can('update', App\Models\Booking::class)
 *
 * PSI tree for ->can('update', 'booking'):
 *   MethodReference
 *    └── ParameterList              <- stringLiteral.parent
 *         |- StringLiteralExpression ('update')   <- stringLiteral (= sourceElement.parent)
 *         └── StringLiteralExpression ('booking')
 *
 * The policy is resolved via PolicyIndexLoader, using the *current file's*
 * route context so that the same binding / model maps to the correct policy
 * when used in different route groups (Customer vs Tutor).
 */
class CustomPolicyGotoDeclarationHandler : GotoDeclarationHandler {

    override fun getGotoDeclarationTargets(
        sourceElement: PsiElement?,
        offset: Int,
        editor: Editor?
    ): Array<PsiElement>? {
        sourceElement ?: return null

        // leaf -> StringLiteralExpression -> ParameterList -> MethodReference
        val stringLiteral = sourceElement.parent as? StringLiteralExpression ?: return null
        val methodCall = stringLiteral.parent?.parent as? MethodReference ?: return null

        if (methodCall.name != "can") return null

        val params = methodCall.parameters

        // Only act when Cmd+Clicking the first argument (the ability name)
        if (params.getOrNull(0) !== stringLiteral) return null

        val abilityName = stringLiteral.contents.takeIf { it.isNotBlank() } ?: return null

        val project = sourceElement.project
        val relativeFilePath = getRelativePath(sourceElement, project)

        // Second argument can be 'booking' (string), Booking::class (imported), or App\Models\Booking::class (FQN)
        val policyClass = resolveSubjectParam(
            param = params.getOrNull(1),
            relativeFilePath = relativeFilePath,
            project = project,
        ) ?: return null

        val method = policyClass.findMethodByName(abilityName) ?: return null
        return arrayOf(method)
    }

    /**
     * Resolves the second ->can() argument to the corresponding [PhpClass] policy,
     * handling both the string-binding form and the ::class form.
     */
    private fun resolveSubjectParam(
        param: PsiElement?,
        relativeFilePath: String,
        project: Project,
    ): PhpClass? {
        param ?: return null
        val index = PolicyIndexLoader.load(project)

        index.findMapForFile(relativeFilePath) ?: return null

        // Route::can('ability', ['binding1', 'binding2']) — array form passes the first
        // entry as the subject; remaining entries are extra args to the policy method.
        val subjectElement: PsiElement? =
            if (param is ArrayCreationExpression) firstArrayElement(param) else param

        val policyInfo = when {
            // 'booking' — look up by route-scoped binding name
            subjectElement is StringLiteralExpression -> {
                val bindingName = subjectElement.contents.takeIf { it.isNotBlank() } ?: return null
                index.resolvePolicy(relativeFilePath, bindingName)
                    ?: index.getPolicyForModel(toFqn(bindingName))
            }
            // Booking::class (imported) or App\Models\Booking::class (FQN) — look up by model FQN
            subjectElement is ClassConstantReference && subjectElement.name == "class" -> {
                val modelFqn = resolveClassRefFqn(subjectElement, project) ?: return null
                index.resolvePolicyForModel(relativeFilePath, modelFqn)
                    ?: index.getPolicyForModel(modelFqn)
            }
            else -> return null
        } ?: return null

        return PhpIndex.getInstance(project)
            .getClassesByFQN(normalizeFqn(policyInfo.className))
            .firstOrNull()
    }

    /**
     * Resolves a `SomeClass::class` PSI node to its fully-qualified class name.
     *
     * Handles all three writing styles:
     *   - `Booking::class`              — short name, resolved via `use` import by PhpStorm PSI
     *   - `App\Models\Booking::class`   — fully-qualified name inline
     *   - `\App\Models\Booking::class`  — fully-qualified with leading backslash
     *
     * Falls back to [PhpIndex.getClassesByName] when IDE reference resolution is unavailable,
     * so that short names resolve correctly even without PSI full resolution.
     */
    private fun resolveClassRefFqn(ref: ClassConstantReference, project: Project): String? {
        // Primary path: IDE resolves the reference through `use` imports and namespace context
        val phpRef = ref.classReference as? PhpReference
        val resolved = phpRef?.resolve()
        if (resolved is PhpClass) {
            return normalizeFqn(resolved.fqn ?: return null)
        }

        val text = ref.classReference?.text ?: return null

        // FQN written inline (contains backslash) — normalize and return directly
        if (text.contains("\\")) {
            return normalizeFqn(text)
        }

        // Short name fallback: look up via PhpIndex (reliable for model names which are unique)
        val phpIndex = PhpIndex.getInstance(project)
        return phpIndex.getClassesByName(text).firstOrNull()?.fqn?.let { normalizeFqn(it) }
    }

    /**
     * Returns the path of the current file relative to the project root,
     * e.g. "routes/customer_api.php" or "app/Http/Controllers/Tutor/BookingController.php".
     */
    private fun getRelativePath(element: PsiElement, project: Project): String {
        val virtualFile = element.containingFile?.virtualFile ?: return ""
        val basePath = project.basePath ?: return ""
        return virtualFile.path.removePrefix("$basePath/")
    }

    /** PhpIndex.getClassesByFQN() requires a leading backslash. */
    private fun normalizeFqn(fqn: String): String =
        if (fqn.startsWith("\\")) fqn else "\\$fqn"

    /**
     * Returns the first value element of an array literal — supports both sequential
     * arrays (`['a', 'b']`) and keyed arrays (`['x' => 'a']`). Skips brackets/commas
     * and finds the inner StringLiteralExpression / ClassConstantReference if the
     * element is wrapped in a PhpPsiElement node.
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

    /** Turns a bare name like 'Booking' into '\App\Models\Booking'; leaves full FQNs untouched. */
    private fun toFqn(name: String): String = when {
        name.contains("\\") -> normalizeFqn(name)
        else -> "\\App\\Models\\$name"
    }
}
