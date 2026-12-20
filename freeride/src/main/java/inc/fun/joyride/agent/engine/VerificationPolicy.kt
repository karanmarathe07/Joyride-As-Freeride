package inc.`fun`.joyride.agent.engine

sealed class AppResolution {
    data class Found(val packageName: String, val label: String) : AppResolution()
    data class Error(val message: String) : AppResolution()
}

object VerificationPolicy {
    /** Expected UI condition after an action. `targetPackage` is used for open_app. */
    data class Context(
        val before: ScreenSnapshot,
        val after: ScreenSnapshot,
        val frameChanged: Boolean,
        val targetPackage: String? = null,
    ) {
        val treeChanged: Boolean get() = before.signature != after.signature
        val changed: Boolean get() = treeChanged || frameChanged
    }

    fun conditionMet(expect: Expectation, ctx: Context): Boolean = when (expect) {
        Expectation.CHANGE -> ctx.changed
        Expectation.NO_CHANGE -> !ctx.changed
        Expectation.KEYBOARD -> ctx.before.keyboardVisible != ctx.after.keyboardVisible
        Expectation.DIALOG -> (ctx.before.dialogVisible != ctx.after.dialogVisible) ||
            (ctx.after.permissionDialog && !ctx.before.permissionDialog) ||
            (ctx.after.dialogVisible && ctx.after.windowTitle != ctx.before.windowTitle && ctx.changed)
        Expectation.FOCUS -> ctx.before.focusedElementId != ctx.after.focusedElementId ||
            ctx.before.focusedEditableId != ctx.after.focusedEditableId
    }

    fun launchVerified(targetPackage: String?, after: ScreenSnapshot): Boolean {
        if (targetPackage.isNullOrBlank()) return false
        return after.packageName == targetPackage
    }

    fun resolveOpenApp(
        query: String,
        installed: List<Pair<String, String>>,
        selfPackages: Set<String>,
    ): AppResolution {
        val raw = query.trim()
        if (raw.isEmpty()) return AppResolution.Error("App name is empty.")
        if (raw.lowercase() in selfPackages.map { it.lowercase() }) {
            return AppResolution.Error("Joyride Free cannot open itself during a session.")
        }
        val q = raw.lowercase()
        installed.firstOrNull { it.second.equals(raw, ignoreCase = true) }?.let {
            if (it.second.lowercase() in selfPackages.map { p -> p.lowercase() }) {
                return AppResolution.Error("Joyride Free cannot open itself during a session.")
            }
            return AppResolution.Found(it.second, it.first)
        }
        installed.firstOrNull { it.first.trim().equals(raw, ignoreCase = true) }?.let {
            if (it.second.lowercase() in selfPackages.map { p -> p.lowercase() }) {
                return AppResolution.Error("Joyride Free cannot open itself during a session.")
            }
            return AppResolution.Found(it.second, it.first)
        }
        val candidates = installed.filter { (label, pkg) ->
            pkg.lowercase() != q && (label.lowercase().startsWith(q) || pkg.lowercase().substringAfterLast('.').startsWith(q))
        }.ifEmpty {
            installed.filter { (label, pkg) -> label.lowercase().contains(q) || pkg.lowercase().contains(q) }
        }.filter { it.second.lowercase() !in selfPackages.map { p -> p.lowercase() } }
        return when {
            candidates.isEmpty() -> AppResolution.Error("No installed app matches “${raw.take(40)}”.")
            candidates.size == 1 -> AppResolution.Found(candidates[0].second, candidates[0].first)
            candidates.map { it.second }.distinct().size == 1 -> AppResolution.Found(candidates[0].second, candidates[0].first)
            else -> AppResolution.Error(
                "App name “${raw.take(30)}” is ambiguous: " +
                    candidates.take(4).joinToString(", ") { "${it.first} (${it.second})" } + "."
            )
        }
    }
}
