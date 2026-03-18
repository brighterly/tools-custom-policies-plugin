package com.brighterly.custompolicy

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.openapi.vfs.VirtualFile
import com.jetbrains.php.PhpIndex
import com.jetbrains.php.lang.psi.elements.*
import java.util.concurrent.Callable
import java.util.concurrent.TimeUnit

/**
 * Resolves policy information directly from PHP source via PhpIndex + PSI.
 *
 * No JSON file needed. Works immediately after installing the plugin.
 * Cache is automatically invalidated by IntelliJ's PSI modification tracker
 * whenever any PHP file in the project changes.
 *
 * Resolution pipeline:
 *   1. Find all PHP classes/interfaces implementing PoliciesMap via PhpIndex
 *   2. Read their POLICIES_MAPPING constants via PSI (resolves ::class references)
 *   3. Find RouteServiceProvider via PhpIndex, parse setPolicies() chains via PSI
 *   4. Build PolicyIndex from resolved data
 */
object PsiPolicyResolver {

    private val LOG = Logger.getInstance(PsiPolicyResolver::class.java)

    private val INDEX_KEY = Key.create<com.intellij.psi.util.CachedValue<PolicyIndex>>(
        "com.brighterly.custompolicy.psiIndex"
    )

    /** Diagnostic info from the last buildIndex call — used by ReloadPolicyIndexAction. */
    @Volatile
    var lastDiagnostic: String = "(not yet run)"
        private set

    /**
     * Returns a fully resolved PolicyIndex by reading live PHP source.
     * Returns empty index if the IDE is currently indexing (DumbMode).
     *
     * Threading: PhpIndex operations require a read action AND must not run
     * inside an IntelliJ 2024+ coroutine scope (which cancels heavyweight
     * index operations).  We therefore ALWAYS run the build on a dedicated
     * pooled thread with an explicit ReadAction — this guarantees we are
     * outside any coroutine scope and have proper read-lock access.
     *
     * The result is cached via CachedValuesManager and invalidated when
     * any PHP file changes (PsiManager.modificationTracker).
     */
    fun resolve(project: Project): PolicyIndex {
        if (DumbService.isDumb(project)) {
            LOG.info("PolicyResolver: IDE is in dumb mode, returning empty index")
            return PolicyIndex.empty()
        }

        // Always run on a pooled thread to escape any coroutine scope.
        // The CachedValuesManager cache makes subsequent calls near-instant.
        return try {
            val future = ApplicationManager.getApplication().executeOnPooledThread(
                Callable {
                    ReadAction.compute<PolicyIndex, RuntimeException> {
                        if (DumbService.isDumb(project)) PolicyIndex.empty()
                        else getCachedIndex(project)
                    }
                }
            )
            future.get(15, TimeUnit.SECONDS)
        } catch (e: Exception) {
            LOG.warn("PolicyResolver: Pooled thread execution failed", e)
            PolicyIndex.empty()
        }
    }

    private fun getCachedIndex(project: Project): PolicyIndex {
        return CachedValuesManager.getManager(project).getCachedValue(
            project,
            INDEX_KEY,
            CachedValueProvider {
                CachedValueProvider.Result.create(
                    buildIndex(project),
                    PsiManager.getInstance(project).modificationTracker
                )
            },
            false
        )
    }

    // -------------------------------------------------------------------------
    // Index building
    // -------------------------------------------------------------------------

    private fun buildIndex(project: Project): PolicyIndex {
        val diag = StringBuilder()
        val phpIndex = PhpIndex.getInstance(project)

        val policiesMapInterface    = normalizeFqn(PolicyPluginSettings.DEFAULT_POLICIES_MAP_INTERFACE)
        val policiesMappingConst    = PolicyPluginSettings.DEFAULT_POLICIES_MAPPING_CONST
        val routeServiceProviderFqn = normalizeFqn(PolicyPluginSettings.DEFAULT_ROUTE_SERVICE_PROVIDER_FQN)

        diag.appendLine("=== Policy Index Build ===")
        diag.appendLine("Interface FQN: $policiesMapInterface")
        diag.appendLine("Mapping const: $policiesMappingConst")
        diag.appendLine("RSP FQN: $routeServiceProviderFqn")

        // Step 1: find every class/interface implementing/extending PoliciesMap.
        // Try multiple approaches for robustness — different PhpStorm versions
        // and indexing states may behave differently.
        val mapClasses = findPoliciesMapImplementors(phpIndex, policiesMapInterface, diag)

        if (mapClasses.isEmpty()) {
            diag.appendLine("RESULT: No PoliciesMap implementors found — returning empty index")
            lastDiagnostic = diag.toString()
            LOG.warn("PolicyResolver: No PoliciesMap implementors found")
            return PolicyIndex.empty()
        }

        diag.appendLine("Found ${mapClasses.size} implementor(s):")
        mapClasses.forEach { diag.appendLine("  - ${it.fqn} (isInterface=${it.isInterface})") }

        val policyMaps = mutableMapOf<String, PolicyMapInfo>()
        val policies   = mutableMapOf<String, PolicyInfo>()

        for (mapClass in mapClasses) {
            val mapFqn    = normalizeFqn(mapClass.fqn ?: continue)
            val namespace = extractNamespace(mapFqn)
            diag.appendLine("\nProcessing: $mapFqn (namespace=$namespace)")

            val rawMapping = readPoliciesMapping(mapClass, phpIndex, policiesMappingConst, diag)
            if (rawMapping.isEmpty()) {
                diag.appendLine("  -> POLICIES_MAPPING is empty or unreadable, skipping")
                continue
            }

            diag.appendLine("  Raw mapping (${rawMapping.size} entries):")
            rawMapping.forEach { (m, p) -> diag.appendLine("    $m => $p") }

            val bindings = mutableMapOf<String, String>()  // bindingName -> policyFQN
            for ((modelFqn, policyFqn) in rawMapping) {
                // Full camelCase name: TutorTask -> "tutorTask"
                val bindingName = inferBindingName(modelFqn)
                bindings[bindingName] = policyFqn

                // Last-word lowercase alias: TutorTask -> "task", FilePack -> "pack".
                val lastWordBinding = inferLastWordBindingName(modelFqn)
                if (lastWordBinding != bindingName) {
                    bindings[lastWordBinding] = policyFqn
                }

                if (!policies.containsKey(policyFqn)) {
                    val policyClass = phpIndex.getClassesByFQN(policyFqn).firstOrNull()
                        ?: phpIndex.getClassesByFQN(policyFqn.trimStart('\\')).firstOrNull()
                    val abilities = policyClass?.let { extractAbilities(it) } ?: emptyList()
                    policies[policyFqn] = PolicyInfo(policyFqn, abilities, modelFqn, namespace)
                    diag.appendLine("  Policy $policyFqn: abilities=${abilities}, found=${policyClass != null}")
                }
            }

            diag.appendLine("  Bindings: $bindings")
            policyMaps[mapFqn] = PolicyMapInfo(mapFqn, namespace, bindings)
        }

        // Step 2: parse RouteServiceProvider to map route files -> PoliciesMap FQNs
        val routeFiles = parseRouteServiceProvider(project, phpIndex, policyMaps.keys, routeServiceProviderFqn, diag)

        diag.appendLine("\nRoute files mapping:")
        if (routeFiles.isEmpty()) diag.appendLine("  (none found)")
        routeFiles.forEach { (rf, mf) -> diag.appendLine("  $rf => $mf") }

        diag.appendLine("\nRESULT: ${policyMaps.size} maps, ${policies.size} policies, ${routeFiles.size} route files")
        lastDiagnostic = diag.toString()
        LOG.info("PolicyResolver: Built index with ${policyMaps.size} maps, ${policies.size} policies, ${routeFiles.size} route files")

        return PolicyIndex(policyMaps, policies, routeFiles)
    }

    /**
     * Finds all classes/interfaces that implement/extend PoliciesMap.
     * Uses multiple strategies for robustness across PhpStorm versions.
     */
    private fun findPoliciesMapImplementors(
        phpIndex: PhpIndex,
        interfaceFqn: String,
        diag: StringBuilder,
    ): List<PhpClass> {
        val fqnBare = interfaceFqn.trimStart('\\')

        // Strategy 1: processAllSubclasses (modern, non-deprecated)
        val result1 = mutableListOf<PhpClass>()
        try {
            phpIndex.processAllSubclasses(fqnBare) { cls ->
                result1.add(cls)
                true
            }
            diag.appendLine("Strategy 1 (processAllSubclasses '$fqnBare'): found ${result1.size}")
        } catch (e: Exception) {
            diag.appendLine("Strategy 1 (processAllSubclasses): FAILED — ${e.message}")
            LOG.warn("processAllSubclasses failed", e)
        }
        if (result1.isNotEmpty()) return result1

        // Strategy 2: deprecated getAllSubclasses (reliable, widely available)
        try {
            @Suppress("DEPRECATION")
            val result2 = phpIndex.getAllSubclasses(fqnBare).toList()
            diag.appendLine("Strategy 2 (getAllSubclasses '$fqnBare'): found ${result2.size}")
            if (result2.isNotEmpty()) return result2
        } catch (e: Exception) {
            diag.appendLine("Strategy 2 (getAllSubclasses): FAILED — ${e.message}")
            LOG.warn("getAllSubclasses failed", e)
        }

        // Strategy 3: getDirectSubclasses (non-recursive, but our maps directly extend PoliciesMap)
        try {
            val result3 = phpIndex.getDirectSubclasses(fqnBare).toList()
            diag.appendLine("Strategy 3 (getDirectSubclasses '$fqnBare'): found ${result3.size}")
            if (result3.isNotEmpty()) return result3
        } catch (e: Exception) {
            diag.appendLine("Strategy 3 (getDirectSubclasses): FAILED — ${e.message}")
            LOG.warn("getDirectSubclasses failed", e)
        }

        // Strategy 4: try with leading backslash
        try {
            @Suppress("DEPRECATION")
            val result4 = phpIndex.getAllSubclasses(interfaceFqn).toList()
            diag.appendLine("Strategy 4 (getAllSubclasses '$interfaceFqn'): found ${result4.size}")
            if (result4.isNotEmpty()) return result4
        } catch (e: Exception) {
            diag.appendLine("Strategy 4 (getAllSubclasses with \\): FAILED — ${e.message}")
        }

        // Strategy 5: look up the interface first, then find implementors by name pattern
        try {
            val iface = phpIndex.getInterfacesByFQN(interfaceFqn).firstOrNull()
                ?: phpIndex.getInterfacesByFQN(fqnBare).firstOrNull()
            diag.appendLine("Strategy 5: Interface lookup: ${iface?.fqn ?: "NOT FOUND"}")
            if (iface != null) {
                val subs = phpIndex.getDirectSubclasses(iface.fqn?.trimStart('\\') ?: fqnBare).toList()
                diag.appendLine("Strategy 5 (getDirectSubclasses via resolved FQN): found ${subs.size}")
                if (subs.isNotEmpty()) return subs
            }
        } catch (e: Exception) {
            diag.appendLine("Strategy 5: FAILED — ${e.message}")
        }

        // Strategy 6: brute-force search by name pattern *PoliciesMap*
        try {
            val byName = mutableListOf<PhpClass>()
            for (suffix in listOf("PoliciesMap")) {
                byName.addAll(phpIndex.getClassesByName(suffix))
                byName.addAll(phpIndex.getInterfacesByName(suffix))
            }
            // Also search for known names
            for (name in listOf("CustomerPoliciesMap", "TutorPoliciesMap", "AdminPoliciesMap")) {
                phpIndex.getInterfacesByName(name).forEach { iface ->
                    if (iface.fqn?.contains("Policies") == true && iface !in byName) {
                        byName.add(iface)
                    }
                }
                phpIndex.getClassesByName(name).forEach { cls ->
                    if (cls.fqn?.contains("Policies") == true && cls !in byName) {
                        byName.add(cls)
                    }
                }
            }
            diag.appendLine("Strategy 6 (name search): found ${byName.size} — ${byName.map { it.fqn }}")
            // Filter to only those that actually have POLICIES_MAPPING constant
            val filtered = byName.filter { cls ->
                cls.ownFields.any { it.isConstant && it.name == "POLICIES_MAPPING" }
            }
            diag.appendLine("Strategy 6 (filtered by POLICIES_MAPPING const): ${filtered.size}")
            if (filtered.isNotEmpty()) return filtered
        } catch (e: Exception) {
            diag.appendLine("Strategy 6 (name search): FAILED — ${e.message}")
        }

        return emptyList()
    }

    // -------------------------------------------------------------------------
    // POLICIES_MAPPING constant reader
    // -------------------------------------------------------------------------

    /**
     * Reads the POLICIES_MAPPING constant from a PhpClass/interface and returns
     * a map of fully-qualified model class -> fully-qualified policy class.
     *
     * Handles entries like:
     *   Booking::class => BookingPolicy::class
     */
    private fun readPoliciesMapping(
        mapClass: PhpClass,
        phpIndex: PhpIndex,
        mappingConstName: String,
        diag: StringBuilder,
    ): Map<String, String> {
        val fields = mapClass.ownFields.toList()
        diag.appendLine("  ownFields (${fields.size}): ${fields.map { "${it.name}(const=${it.isConstant})" }}")

        val constant = fields.firstOrNull {
            it.isConstant && it.name == mappingConstName
        }
        if (constant == null) {
            diag.appendLine("  Constant '$mappingConstName' NOT FOUND in ownFields")
            // Try findFieldByName as fallback
            val fallbackField = mapClass.findFieldByName(mappingConstName, false)
            diag.appendLine("  findFieldByName fallback: ${fallbackField?.name ?: "NOT FOUND"} (const=${fallbackField?.isConstant})")
            if (fallbackField == null || !fallbackField.isConstant) return emptyMap()
            return readPoliciesMappingFromField(fallbackField, mapClass, phpIndex, diag)
        }

        return readPoliciesMappingFromField(constant, mapClass, phpIndex, diag)
    }

    private fun readPoliciesMappingFromField(
        constant: Field,
        mapClass: PhpClass,
        phpIndex: PhpIndex,
        diag: StringBuilder,
    ): Map<String, String> {
        // Use the Field API to get the default value — this forces AST loading on demand
        // for stub-backed ClassConstImpl elements returned by PhpIndex.getAllSubclasses().
        val defaultValue = constant.defaultValue
        diag.appendLine("  defaultValue type: ${defaultValue?.javaClass?.simpleName ?: "null"}")
        diag.appendLine("  defaultValue text (first 200): ${defaultValue?.text?.take(200) ?: "null"}")

        val arrayExpr = defaultValue as? ArrayCreationExpression
        if (arrayExpr == null) {
            // Try navigating PSI children directly as another fallback
            diag.appendLine("  defaultValue is NOT ArrayCreationExpression, trying PSI children...")
            val childArray = PsiTreeUtil.findChildOfType(constant, ArrayCreationExpression::class.java)
            diag.appendLine("  PsiTreeUtil child search: ${childArray?.javaClass?.simpleName ?: "null"}")
            if (childArray == null) return emptyMap()
            return readArrayEntries(childArray, mapClass, phpIndex, diag)
        }

        return readArrayEntries(arrayExpr, mapClass, phpIndex, diag)
    }

    private fun readArrayEntries(
        arrayExpr: ArrayCreationExpression,
        mapClass: PhpClass,
        phpIndex: PhpIndex,
        diag: StringBuilder,
    ): Map<String, String> {
        val mapFqn = mapClass.fqn ?: return emptyMap()
        val containingNamespace = mapFqn.trimStart('\\').split("\\").dropLast(1).joinToString("\\")

        val siblingDir: VirtualFile? = mapClass.containingFile?.virtualFile?.parent
        diag.appendLine("  containingNamespace: $containingNamespace")
        diag.appendLine("  siblingDir: ${siblingDir?.path ?: "null"}")

        // Extract `use` imports from the containing file so we can resolve short names
        // like Booking (imported via `use App\Models\Booking;`) that aren't in the same namespace.
        val useImports = extractUseImports(mapClass)
        diag.appendLine("  use imports (${useImports.size}): $useImports")

        val hashElements = PsiTreeUtil.getChildrenOfType(arrayExpr, ArrayHashElement::class.java)
        diag.appendLine("  ArrayHashElements: ${hashElements?.size ?: 0}")

        if (hashElements == null || hashElements.isEmpty()) {
            val children = arrayExpr.children
            diag.appendLine("  Direct children (${children.size}): ${children.map { it.javaClass.simpleName }}")
            return emptyMap()
        }

        val result = mutableMapOf<String, String>()
        for (hashElement in hashElements) {
            val keyText = hashElement.key?.text ?: "?"
            val valueText = hashElement.value?.text ?: "?"
            val modelFqn  = resolveClassConstFqn(hashElement.key,   phpIndex, containingNamespace, siblingDir, useImports)
            val policyFqn = resolveClassConstFqn(hashElement.value, phpIndex, containingNamespace, siblingDir, useImports)
            if (modelFqn == null || policyFqn == null) {
                diag.appendLine("    UNRESOLVED: $keyText => $valueText (model=$modelFqn, policy=$policyFqn)")
                continue
            }
            result[modelFqn] = policyFqn
        }
        return result
    }

    /**
     * Extracts `use` import statements from the PHP file containing [mapClass].
     * Returns a map of short name (or alias) -> fully-qualified name.
     *
     * e.g. `use App\Models\Booking;` -> {"Booking" -> "\App\Models\Booking"}
     */
    private fun extractUseImports(mapClass: PhpClass): Map<String, String> {
        val file = mapClass.containingFile ?: return emptyMap()
        val result = mutableMapOf<String, String>()

        // PhpUseList elements represent `use` statements in the file
        PsiTreeUtil.collectElementsOfType(file, PhpUseList::class.java)
            .forEach { useList ->
                for (declaration in useList.declarations) {
                    val shortName = declaration.aliasName
                        ?: declaration.name
                        ?: continue
                    val fqn = declaration.fqn ?: continue
                    result[shortName] = normalizeFqn(fqn)
                }
            }

        return result
    }

    /**
     * Resolves a `SomeClass::class` PSI expression to its fully-qualified class name.
     * Uses PhpStorm's built-in reference resolution (honours `use` imports and same-namespace).
     *
     * Resolution order (stops at first success):
     *   1. PhpStorm PSI reference resolution — handles `use` imports and same-namespace.
     *   2. FQN lookup in PhpIndex using [preferredNamespace] — works once the file is indexed.
     *   3. Sibling-file check — if a PHP file named `$shortName.php` exists in [siblingDir]
     *      (or the element's own containing directory as fallback), the FQN is unambiguously
     *      `preferredNamespace\shortName`.
     *   4. Global short-name search — unique name wins outright; ambiguous names are ranked
     *      by namespace segment overlap with [preferredNamespace].
     */
    private fun resolveClassConstFqn(
        expr: PsiElement?,
        phpIndex: PhpIndex,
        preferredNamespace: String? = null,
        siblingDir: VirtualFile? = null,
        useImports: Map<String, String> = emptyMap(),
    ): String? {
        val ref = expr as? ClassConstantReference ?: return null
        if (ref.name != "class") return null

        // 1. Primary: let the IDE resolve the class reference (handles `use` imports + same-namespace)
        val resolved = (ref.classReference as? PhpReference)?.resolve()
        if (resolved is PhpClass) {
            return normalizeFqn(resolved.fqn ?: return null)
        }

        val shortName = ref.classReference?.text ?: return null

        // 1b. Check explicit `use` imports from the file (critical when PSI resolution
        //     doesn't work, e.g. on pooled threads or during partial indexing)
        useImports[shortName]?.let { return it }

        if (preferredNamespace != null) {
            val fqn = normalizeFqn("$preferredNamespace\\$shortName")

            // 2. FQN lookup — with and without leading backslash for PhpIndex compatibility
            phpIndex.getClassesByFQN(fqn).firstOrNull()?.fqn?.let { return normalizeFqn(it) }
            phpIndex.getClassesByFQN(fqn.trimStart('\\')).firstOrNull()?.fqn?.let { return normalizeFqn(it) }

            // Also try interfaces (PoliciesMap implementors are interfaces)
            phpIndex.getInterfacesByFQN(fqn).firstOrNull()?.fqn?.let { return normalizeFqn(it) }
            phpIndex.getInterfacesByFQN(fqn.trimStart('\\')).firstOrNull()?.fqn?.let { return normalizeFqn(it) }

            // 3. Sibling-file check — if $shortName.php sits alongside the map interface file,
            //    the class MUST be in the same namespace.
            val dir = siblingDir ?: expr.containingFile?.virtualFile?.parent
            if (dir?.findChild("$shortName.php") != null) {
                return fqn
            }
        }

        // 4. Global fallback — unique name wins immediately; ambiguous names are ranked by
        //    namespace segment overlap with preferredNamespace.
        val globalClasses = phpIndex.getClassesByName(shortName)
        if (globalClasses.size == 1) return globalClasses.first().fqn?.let { normalizeFqn(it) }

        val globalInterfaces = phpIndex.getInterfacesByName(shortName)
        if (globalInterfaces.size == 1) return globalInterfaces.first().fqn?.let { normalizeFqn(it) }

        // Combine all candidates and score by namespace overlap
        val candidates = (globalClasses + globalInterfaces).toList()
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) return candidates.first().fqn?.let { normalizeFqn(it) }

        if (preferredNamespace != null) {
            val preferredParts = preferredNamespace.split("\\").map { it.lowercase() }.toSet()
            val scored = candidates.map { cls ->
                val namespaceParts = (cls.fqn ?: "").trimStart('\\').split("\\").dropLast(1)
                val score = namespaceParts.count { it.lowercase() in preferredParts }
                cls to score
            }
            val best = scored.maxOf { it.second }
            val winners = scored.filter { it.second == best }
            if (winners.size == 1) return winners.first().first.fqn?.let { normalizeFqn(it) }
        }

        // Still ambiguous — refuse to guess
        return null
    }

    // -------------------------------------------------------------------------
    // RouteServiceProvider parser
    // -------------------------------------------------------------------------

    /**
     * Finds RouteServiceProvider via PhpIndex, then walks its PSI to locate
     * all ->setPolicies(XxxMap::POLICIES_MAPPING) chains and the ->group('routes/xxx.php')
     * at the end of each chain.
     */
    private fun parseRouteServiceProvider(
        project: Project,
        phpIndex: PhpIndex,
        knownMapFqns: Set<String>,
        providerFqn: String,
        diag: StringBuilder,
    ): Map<String, String> {
        diag.appendLine("\n--- RouteServiceProvider parsing ---")
        diag.appendLine("Looking for: $providerFqn")
        diag.appendLine("Known map FQNs: $knownMapFqns")

        val providerClass = phpIndex.getClassesByFQN(providerFqn).firstOrNull()
            ?: phpIndex.getClassesByFQN(providerFqn.trimStart('\\')).firstOrNull()

        if (providerClass == null) {
            diag.appendLine("RouteServiceProvider NOT FOUND in PhpIndex")
            return emptyMap()
        }

        diag.appendLine("Found RSP: ${providerClass.fqn}")
        val providerFile = providerClass.containingFile
        if (providerFile == null) {
            diag.appendLine("RSP containingFile is null")
            return emptyMap()
        }
        diag.appendLine("RSP file: ${providerFile.virtualFile?.path ?: "null"}")

        val allMethodRefs = PsiTreeUtil.collectElementsOfType(providerFile, MethodReference::class.java)
        diag.appendLine("Total MethodReferences in file: ${allMethodRefs.size}")

        val setPoliciesRefs = allMethodRefs.filter { it.name == "setPolicies" }
        diag.appendLine("setPolicies calls found: ${setPoliciesRefs.size}")

        val result = mutableMapOf<String, String>()

        setPoliciesRefs.forEach { setPoliciesRef ->
            diag.appendLine("  setPolicies call:")
            diag.appendLine("    text (first 100): ${setPoliciesRef.text?.take(100)}")
            diag.appendLine("    params: ${setPoliciesRef.parameters.size}")

            val mapFqn = resolveSetPoliciesArg(setPoliciesRef, phpIndex, knownMapFqns, diag)
            if (mapFqn == null) {
                diag.appendLine("    -> Could not resolve map FQN")
                return@forEach
            }

            val routeFile = findGroupRouteFile(setPoliciesRef, diag)
            if (routeFile == null) {
                diag.appendLine("    -> Could not find group route file")
                return@forEach
            }

            diag.appendLine("    -> Mapped: $routeFile => $mapFqn")
            result[routeFile] = mapFqn
        }

        return result
    }

    /**
     * Resolves the FQN of the PoliciesMap class passed to ->setPolicies(XxxMap::POLICIES_MAPPING).
     */
    private fun resolveSetPoliciesArg(
        ref: MethodReference,
        phpIndex: PhpIndex,
        knownMapFqns: Set<String>,
        diag: StringBuilder,
    ): String? {
        val firstParam = ref.parameters.firstOrNull()
        diag.appendLine("    first param type: ${firstParam?.javaClass?.simpleName ?: "null"}")
        diag.appendLine("    first param text: ${firstParam?.text?.take(100) ?: "null"}")

        val arg = firstParam as? ClassConstantReference
        if (arg == null) {
            diag.appendLine("    first param is NOT ClassConstantReference")
            return null
        }

        val resolved = (arg.classReference as? PhpReference)?.resolve()
        diag.appendLine("    classReference resolved: ${resolved?.javaClass?.simpleName ?: "null"}")

        val fqn = if (resolved is PhpClass) {
            normalizeFqn(resolved.fqn ?: return null)
        } else {
            val shortName = arg.classReference?.text ?: return null
            diag.appendLine("    short name: $shortName")
            val byName = phpIndex.getClassesByName(shortName).firstOrNull()?.fqn?.let { normalizeFqn(it) }
            val byIface = phpIndex.getInterfacesByName(shortName).firstOrNull()?.fqn?.let { normalizeFqn(it) }
            diag.appendLine("    getClassesByName: $byName, getInterfacesByName: $byIface")
            byName ?: byIface ?: return null
        }

        diag.appendLine("    resolved FQN: $fqn, in knownMapFqns: ${fqn in knownMapFqns}")
        return fqn.takeIf { it in knownMapFqns }
    }

    /**
     * Walks up the PSI tree from a ->setPolicies() MethodReference until it finds
     * the enclosing ->group(base_path('routes/xxx.php')) call in the same chain.
     * Returns the route file path (e.g. "routes/customer_api.php") or null.
     */
    private fun findGroupRouteFile(setPoliciesRef: MethodReference, diag: StringBuilder): String? {
        var current: PsiElement = setPoliciesRef
        var depth = 0
        while (depth < 20) {  // safety limit
            current = current.parent ?: return null
            depth++
            if (current is MethodReference) {
                diag.appendLine("    walk up [$depth]: MethodReference name='${current.name}'")
                if (current.name == "group") {
                    val params = current.parameters
                    diag.appendLine("    group params: ${params.size}, first type: ${params.firstOrNull()?.javaClass?.simpleName}")
                    val firstParam = params.firstOrNull()

                    // Try FunctionReference (base_path(...))
                    if (firstParam is FunctionReference) {
                        diag.appendLine("    FunctionReference name: ${firstParam.name}")
                        if (firstParam.name == "base_path") {
                            val pathArg = firstParam.parameters.firstOrNull() as? StringLiteralExpression
                            diag.appendLine("    base_path arg: ${pathArg?.contents}")
                            return pathArg?.contents
                        }
                    }

                    // Try StringLiteralExpression directly (group('routes/xxx.php'))
                    if (firstParam is StringLiteralExpression) {
                        diag.appendLine("    direct string: ${firstParam.contents}")
                        return firstParam.contents
                    }

                    diag.appendLine("    group() found but first param is neither base_path() nor string")
                    // Don't return null here — there might be an outer group() that IS the one we want
                }
            } else {
                diag.appendLine("    walk up [$depth]: ${current.javaClass.simpleName}")
            }
        }
        return null
    }

    // -------------------------------------------------------------------------
    // Ability extraction
    // -------------------------------------------------------------------------

    /**
     * Returns public non-magic methods declared directly on the policy class
     * (excludes inherited methods from HandlesAuthorization and other traits).
     */
    private fun extractAbilities(policyClass: PhpClass): List<String> =
        policyClass.methods
            .filter { method ->
                method.containingClass?.fqn?.trimStart('\\') == policyClass.fqn?.trimStart('\\') &&
                    method.modifier.isPublic &&
                    !method.name.startsWith("__")  // covers __construct, __invoke, etc.
            }
            .map { it.name }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun normalizeFqn(fqn: String): String =
        if (fqn.startsWith("\\")) fqn else "\\$fqn"

    /** \App\Policies\Tutor\TutorPoliciesMap or \App\Policy\Tutor\TutorPoliciesMap -> "Tutor" */
    private fun extractNamespace(fqn: String): String? {
        val parts = fqn.trimStart('\\').split("\\")
        val idx = parts.indexOfFirst {
            it.equals("Policies", ignoreCase = true) || it.equals("Policy", ignoreCase = true)
        }
        return if (idx >= 0 && idx + 1 < parts.size) parts[idx + 1] else null
    }

    /** \App\Models\Booking -> "booking" */
    private fun inferBindingName(modelFqn: String): String {
        val name = modelFqn.split("\\").last()
        return name.first().lowercaseChar() + name.drop(1)
    }

    /** \App\Models\TutorTask -> "task", \App\Models\FilePack -> "pack", \App\Models\Booking -> "booking" */
    private fun inferLastWordBindingName(modelFqn: String): String {
        val fullName = modelFqn.split("\\").last()
        val words = Regex("[A-Z][a-z0-9]*").findAll(fullName).toList()
        return if (words.isEmpty()) fullName.lowercase()
        else words.last().value.first().lowercaseChar() + words.last().value.drop(1)
    }
}
