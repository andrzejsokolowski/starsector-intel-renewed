package intelrenewed

import com.fs.starfarer.api.EveryFrameScript
import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CoreUITabId
import com.fs.starfarer.api.ui.UIComponentAPI
import com.fs.starfarer.api.ui.UIPanelAPI
import com.fs.starfarer.campaign.CampaignState
import com.fs.state.AppDriver
import intelrenewed.uiframework.ReflectionUtils.getMethodsMatching
import intelrenewed.uiframework.ReflectionUtils.invoke
import intelrenewed.uiframework.getChildrenCopy
import intelrenewed.uiframework.parent

/**
 * Watches the campaign core UI and, while the intel tab is open, hands its list screen to
 * [IntelScreenController] for filtering and decoration.
 *
 * Same structure as the refit hook in Hullmods - Renewed: run while paused, only on the INTEL tab,
 * grab the core UI (also when it lives inside a docking dialog), then find the intel tab by a stable
 * method name (`getEventsPanel`) rather than by its obfuscated class name.
 */
class IntelScreenInjector : EveryFrameScript {

    /** The intel tab, while it is open and still on the screen. */
    private var found: UIComponentAPI? = null

    override fun isDone(): Boolean = false
    override fun runWhilePaused(): Boolean = true

    override fun advance(amount: Float) {
        val sector = Global.getSector() ?: return
        val ui = sector.campaignUI ?: return
        if (ui.currentCoreTab != CoreUITabId.INTEL) {
            IntelScreenController.notifyTabClosed()
            found = null
            return
        }

        val state = AppDriver.getInstance().currentState
        if (state !is CampaignState) return

        val dialog = runCatching { state.invoke("getEncounterDialog") }.getOrNull()
        val core = runCatching {
            (if (dialog != null) dialog.invoke("getCoreUI") else state.invoke("getCore")) as? UIPanelAPI
        }.getOrNull() ?: return

        // Found once for each time the tab is open: the whole screen is a lot to search every frame.
        val intelTab = found?.takeIf { it.isUnder(core) }
            ?: findDescendant(core) { it.hasMethod(MARKER_METHOD) }
            ?: return
        found = intelTab
        val events = runCatching { intelTab.invoke("getEventsPanel") as? UIPanelAPI }.getOrNull() ?: return
        runCatching { IntelScreenController.process(events) }
            .onFailure { IntelScreenController.reportFailure(it) }
    }

    companion object {
        /** Unique to the intel tab among core UI panels; survives obfuscation. */
        private const val MARKER_METHOD = "getEventsPanel"

        /** Whether this component still hangs under [root]: a rebuilt screen leaves the old one loose. */
        private fun UIComponentAPI.isUnder(root: UIComponentAPI): Boolean {
            var at: UIComponentAPI? = this
            var steps = 0
            while (at != null && steps++ < 32) {
                if (at === root) return true
                at = runCatching { at?.parent }.getOrNull()
            }
            return false
        }

        fun UIComponentAPI.hasMethod(name: String): Boolean = getMethodsMatching(name).isNotEmpty()

        /** Depth-first search of the UI tree for the first component matching [predicate]. */
        fun findDescendant(root: UIComponentAPI, predicate: (UIComponentAPI) -> Boolean): UIComponentAPI? {
            if (predicate(root)) return root
            if (root is UIPanelAPI) {
                for (child in runCatching { root.getChildrenCopy() }.getOrDefault(emptyList())) {
                    findDescendant(child, predicate)?.let { return it }
                }
            }
            return null
        }
    }
}
