package inc.`fun`.joyride.agent.engine

import inc.`fun`.joyride.draw.AnnotationTarget
import inc.`fun`.joyride.draw.NormalizedRect
import inc.`fun`.joyride.draw.ReconcileUpdate

/**
 * Keeps element annotations tied to the screen state where their target was found.
 * Targets that moved are updated; targets that disappeared, changed app or became ambiguous are removed.
 */
object AnnotationTracker {
    fun reconcile(targets: List<AnnotationTarget>, snapshot: ScreenSnapshot): List<ReconcileUpdate> {
        if (targets.isEmpty()) return emptyList()
        val updates = ArrayList<ReconcileUpdate>()
        val sw = snapshot.screenWidth
        val sh = snapshot.screenHeight
        for (t in targets) {
            if (snapshot.packageName.isBlank() || snapshot.packageName != t.packageName || sw <= 0 || sh <= 0) {
                updates += ReconcileUpdate(t.groupId, remove = true)
                continue
            }
            val matches = snapshot.elements.filter { e -> !e.bounds.isEmpty && identityMatches(t, e) }
            if (matches.isEmpty()) {
                updates += ReconcileUpdate(t.groupId, remove = true)
                continue
            }
            val distinctBounds = matches.map { it.bounds }.distinct()
            if (distinctBounds.size > 1) {
                // Several different visible controls match the old identity: too uncertain to point again.
                updates += ReconcileUpdate(t.groupId, remove = true)
                continue
            }
            val bounds = matches.first().bounds
            val rect = NormalizedRect(
                bounds.left.toFloat() / sw * 1000f,
                bounds.top.toFloat() / sh * 1000f,
                bounds.right.toFloat() / sw * 1000f,
                bounds.bottom.toFloat() / sh * 1000f,
            ).normalized().clamped()
            val moved = kotlin.math.abs(rect.left - t.rect.left) > 1f ||
                kotlin.math.abs(rect.top - t.rect.top) > 1f ||
                kotlin.math.abs(rect.right - t.rect.right) > 1f ||
                kotlin.math.abs(rect.bottom - t.rect.bottom) > 1f
            if (moved) updates += ReconcileUpdate(t.groupId, rect = rect)
        }
        return updates
    }

    private fun identityMatches(target: AnnotationTarget, element: UiElement): Boolean {
        if (target.role.isNotBlank() && element.role != target.role) return false
        if (target.resourceShort.isNotBlank()) {
            if (element.resourceShort != target.resourceShort) return false
            return target.label.isBlank() || element.label == target.label || element.resourceShort.isNotBlank()
        }
        return target.label.isNotBlank() && element.label == target.label
    }
}
