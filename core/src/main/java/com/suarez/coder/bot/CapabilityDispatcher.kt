package com.suarez.coder.bot

/** Araç izin sınıfları (capability dispatch maskesi). */
enum class ToolPermission {
    /** Dosya okuma/arama. */
    READ,

    /** Dosya yazma/patch. */
    WRITE,

    /** Kabuk/gradle çalıştırma. */
    EXECUTE,

    /** Web/arama. */
    NETWORK,

    /** GitHub PR açma (kullanıcı onayı zorunlu). */
    PR_CREATE,

    /** Merge TALEBİ hazırlama — otomatik merge asla yoktur (allowAutoMerge=false). */
    MERGE_REQUEST,

    /** Sürüm yayınlama (kullanıcı onayı zorunlu). */
    RELEASE,
}

/**
 * Capability → tool/skill kümesi ve izin maskesi dağıtıcısı.
 *
 * Sert garantiler:
 * - [RoutingDecision.readOnly] true ise WRITE/EXECUTE/PR_CREATE/MERGE_REQUEST/RELEASE araçları ASLA verilmez.
 * - [BotCapability.PrMergeRelease] her zaman [CapabilityGrant.requiresUserConfirm] = true.
 * - Merge yürütme aracı hiçbir capability'de yoktur (allowAutoMerge=false değişmezi).
 */
object CapabilityDispatcher {
    // Araç adları (app ToolRegistry adlarıyla hizalı, salt-okunur küme).
    const val TOOL_READ_FILE = "read_file"
    const val TOOL_RG_SEARCH = "rg_search"
    const val TOOL_LIST_FILES = "list_files"
    const val TOOL_GIT_INSPECT = "git_inspect"
    const val TOOL_PATCH_FILE = "patch_file"
    const val TOOL_WRITE_FILE = "write_file"
    const val TOOL_RUN_SHELL = "run_shell"
    const val TOOL_RUN_GRADLE = "run_gradle"
    const val TOOL_WEB_SEARCH = "web_search"
    const val TOOL_GITHUB_PR = "github_open_pr"
    const val TOOL_GITHUB_RELEASE = "github_release"
    const val TOOL_GARDENER_SCAN = "gardener_scan"
    const val TOOL_AUTOPILOT_RUN = "autopilot_run"
    const val TOOL_SECURITY_SCAN = "security_scan"

    private val READ_ONLY_TOOLS =
        setOf(
            TOOL_READ_FILE,
            TOOL_RG_SEARCH,
            TOOL_LIST_FILES,
            TOOL_GIT_INSPECT,
        )

    private val WRITE_TOOLS = setOf(TOOL_PATCH_FILE, TOOL_WRITE_FILE)
    private val EXECUTE_TOOLS = setOf(TOOL_RUN_SHELL, TOOL_RUN_GRADLE)

    data class CapabilityGrant(
        val capability: BotCapability,
        val tools: Set<String>,
        val permissions: Set<ToolPermission>,
        /** PR/merge/release gibi geri döndürülemez adımlar kullanıcı onayı gerektirir. */
        val requiresUserConfirm: Boolean,
        val readOnly: Boolean,
    ) {
        /** allowAutoMerge değişmezi: dispatch katmanında asla true olamaz. */
        val allowAutoMerge: Boolean get() = false
    }

    fun dispatch(
        capability: BotCapability,
        readOnly: Boolean,
    ): CapabilityGrant {
        val base = toolsFor(capability)
        val tools = if (readOnly) filterReadOnly(base) else base
        val permissions = permissionsFor(capability, readOnly)
        return CapabilityGrant(
            capability = capability,
            tools = tools,
            permissions = permissions,
            requiresUserConfirm = capability == BotCapability.PrMergeRelease,
            readOnly = readOnly,
        )
    }

    /** Bir karar için tam dağıtım. */
    fun dispatch(decision: RoutingDecision): CapabilityGrant = dispatch(decision.capability, decision.readOnly)

    /** Salt-okunur filtre: yazma/yürütme/yayınlama araçlarını her zaman düşürür. */
    fun filterReadOnly(tools: Set<String>): Set<String> =
        tools
            .filter { tool ->
                when (tool) {
                    TOOL_PATCH_FILE, TOOL_WRITE_FILE, TOOL_RUN_SHELL, TOOL_RUN_GRADLE,
                    TOOL_GITHUB_PR, TOOL_GITHUB_RELEASE, TOOL_AUTOPILOT_RUN,
                    -> false

                    else -> true
                }
            }.toSet()

    private fun toolsFor(capability: BotCapability): Set<String> =
        when (capability) {
            BotCapability.Coding -> READ_ONLY_TOOLS + WRITE_TOOLS + EXECUTE_TOOLS + TOOL_GIT_INSPECT
            BotCapability.Research -> READ_ONLY_TOOLS + TOOL_WEB_SEARCH
            BotCapability.Gardener -> READ_ONLY_TOOLS + TOOL_GARDENER_SCAN
            BotCapability.Autopilot -> READ_ONLY_TOOLS + WRITE_TOOLS + EXECUTE_TOOLS + TOOL_AUTOPILOT_RUN
            BotCapability.SecurityAudit -> READ_ONLY_TOOLS + TOOL_SECURITY_SCAN
            BotCapability.PrMergeRelease -> READ_ONLY_TOOLS + TOOL_GITHUB_PR + TOOL_GITHUB_RELEASE
        }

    private fun permissionsFor(
        capability: BotCapability,
        readOnly: Boolean,
    ): Set<ToolPermission> {
        val perms = mutableSetOf(ToolPermission.READ)
        // Araştırma salt-okunurken de web araması yapabilir.
        if (capability == BotCapability.Research) perms += ToolPermission.NETWORK
        if (readOnly) return perms
        return when (capability) {
            BotCapability.Coding -> {
                perms + ToolPermission.WRITE + ToolPermission.EXECUTE
            }

            BotCapability.Research -> {
                perms + ToolPermission.NETWORK
            }

            BotCapability.Gardener -> {
                perms + ToolPermission.EXECUTE
            }

            BotCapability.Autopilot -> {
                perms + ToolPermission.WRITE + ToolPermission.EXECUTE
            }

            BotCapability.SecurityAudit -> {
                perms
            }

            BotCapability.PrMergeRelease -> {
                perms + ToolPermission.PR_CREATE +
                    ToolPermission.MERGE_REQUEST + ToolPermission.RELEASE
            }
        }
    }
}
