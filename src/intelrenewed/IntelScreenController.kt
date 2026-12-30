package intelrenewed

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin
import com.fs.starfarer.api.ui.ButtonAPI
import com.fs.starfarer.api.ui.CustomPanelAPI
import com.fs.starfarer.api.ui.TextFieldAPI
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.ui.UIComponentAPI
import com.fs.starfarer.api.ui.UIPanelAPI
import com.fs.starfarer.api.util.Misc
import intelrenewed.IntelScreenInjector.Companion.findDescendant
import intelrenewed.IntelScreenInjector.Companion.hasMethod
import intelrenewed.uiframework.AreaCheckbox
import intelrenewed.uiframework.Button
import intelrenewed.uiframework.CustomPanel
import intelrenewed.uiframework.Font
import intelrenewed.uiframework.ReflectionUtils.getFieldsMatching
import intelrenewed.uiframework.ReflectionUtils.invoke
import intelrenewed.uiframework.Text
import intelrenewed.uiframework.TextField
import intelrenewed.uiframework.Tooltip
import intelrenewed.uiframework.bottom
import intelrenewed.uiframework.drawBorder
import intelrenewed.uiframework.getChildrenCopy
import intelrenewed.uiframework.getFontPath
import intelrenewed.uiframework.left
import intelrenewed.uiframework.onClick
import intelrenewed.uiframework.playSound
import intelrenewed.uiframework.right
import intelrenewed.uiframework.top
import intelrenewed.uiframework.width
import org.lwjgl.opengl.GL11

/**
 * Everything that happens to the intel list screen while it is open.
 *
 * Each frame the injector hands over the game's intel panel. When the game has (re)built its row
 * list — it does so on opening, on every category click, on every intel button — the controller:
 *  1. pulls the rows of hidden entries (and of entries not matching the search) out of the list,
 *  2. drops the matching icons from the map,
 *  3. rebuilds the category bar with our own set and counts ([TagBar]).
 * The game's own list, rows and buttons are reused; nothing is drawn twice and no intel object is
 * touched.
 *
 * On top of that it adds a small strip over the map's top edge — search box, Customize button,
 * Hide-entry / Hide-kind for the selected entry, and a Show-hidden toggle — and owns the Customize
 * window ([CustomizePanel]).
 *
 * The screen is recognised by identity of its row list: the game recreates that list (and every
 * child of the panel, ours included) when the screen is resized or reopened, and that is exactly
 * when we must inject again.
 */
object IntelScreenController {

    private val log = Global.getLogger(IntelScreenController::class.java)

    private const val ROW_H = 22f
    private const val STRIP_PAD = 4f

    /** Nanoseconds without a new letter before the search is applied: it rebuilds the whole list. */
    private const val TYPING_PAUSE = 250_000_000L

    private const val TEXT_HIDE_ENTRY = "Hide this entry"
    private const val TEXT_UNHIDE_ENTRY = "Unhide this entry"
    private const val TEXT_HIDE_KIND = "Hide all like this"
    private const val TEXT_UNHIDE_KIND = "Unhide all like this"

    private const val TEXT_SHOW_HIDDEN = "Show hidden"

    /** What a button needs around its text: the cut corners. */
    private const val BUTTON_TEXT_PAD = 16f

    private var boundPanel: UIPanelAPI? = null
    private var boundList: Any? = null
    /** The category bar of [boundPanel]. The game makes it together with the row list. */
    private var boundTags: Any? = null
    private var lastSignature = ""
    private var lastInputs = ""
    private var pendingScrollY: Float? = null

    /** What the search box said last frame, and when that last changed. */
    private var typedText = ""
    private var typedAt = 0L

    /** Invisible full-panel layer that catches the right-click hiding gestures on the rows. It never
     *  consumes anything but its own two gestures, so normal clicking is untouched. */
    private var gestureLayer: CustomPanelAPI? = null

    private var strip: CustomPanelAPI? = null
    /** The strip was taken down because the selected entry draws its own big panel over the map. */
    private var stripHiddenForLargeDesc = false
    /** A collapse/expand click asked for the strip to be rebuilt; done on the next frame, never
     *  from inside the click itself. */
    private var stripRebuildRequested = false
    private var searchField: TextFieldAPI? = null
    private var hideEntryBtn: ButtonAPI? = null
    private var hideKindBtn: ButtonAPI? = null
    private var showHiddenBox: ButtonAPI? = null
    private var lastHideEntryText = ""
    private var lastHideKindText = ""

    private var failureCount = 0

    // --- Entry points --------------------------------------------------------------------------

    fun process(panel: UIPanelAPI) {
        val list = panel.invoke("getList") ?: return
        if (list !== boundList || panel !== boundPanel) bind(panel, list)

        // The search box is the source of truth for the search text while it exists.
        searchField?.let { f ->
            val t = runCatching { f.text }.getOrNull() ?: ""
            if (t != typedText) {
                typedText = t
                typedAt = System.nanoTime()
            }
            if (t != ViewState.searchText && System.nanoTime() - typedAt >= TYPING_PAUSE) ViewState.searchText = t
        }

        // Our own inputs changed (a hide/unhide, the search text, the reveal toggle): rows we removed
        // earlier may have to come back, and we only ever remove, so let the game rebuild its full
        // list first and filter that.
        val inputs = filterInputs()
        if (inputs != lastInputs) {
            lastInputs = inputs
            runCatching { refreshFromGame(panel, list) }
                .onFailure { log.error("Intel Renewed: could not ask the game to rebuild the intel list.", it) }
        }

        // Looked up once per panel: the search goes through every row of the list before it gets there.
        val tags = boundTags ?: findTags(panel)?.also { boundTags = it }
        val sig = signature(list, tags)
        if (sig != lastSignature) {
            applyFilter(panel, list, tags)
            lastSignature = signature(list, tags)
            pendingScrollY?.let { y ->
                pendingScrollY = null
                runCatching {
                    val scroller = list.invoke("getScroller") ?: return@runCatching
                    scroller.invoke("setYOffset", y)
                    scroller.invoke("clampOffset")
                }
            }
        }

        updateStripVisibility(panel)
        updateStripButtons(panel)
        CustomizePanel.advance(panel)
    }

    /**
     * Some entries (modded price tables and the like) replace the map with a big panel of their
     * own, drawn over everything including our strip. While such an entry is selected the strip
     * is taken down, and it comes back when the map does. Also carries out a pending
     * collapse / expand.
     */
    private fun updateStripVisibility(panel: UIPanelAPI) {
        val sel = selectedIntel(panel)
        val covered = sel != null && runCatching { sel.hasLargeDescription() }.getOrDefault(false)
        if (covered) {
            if (strip != null) {
                removeStrip(panel)
                stripHiddenForLargeDesc = true
            }
            return
        }
        if (stripRebuildRequested || stripHiddenForLargeDesc) {
            stripRebuildRequested = false
            stripHiddenForLargeDesc = false
            removeStrip(panel)
            runCatching { injectStrip(panel) }.onFailure { log.error("Intel Renewed: could not rebuild the search strip.", it) }
        }
    }

    private fun removeStrip(panel: UIPanelAPI) {
        // The next box starts with the search text, so letters typed a moment ago must be in it.
        searchField?.let { f -> runCatching { f.text }.getOrNull()?.let { ViewState.searchText = it } }
        strip?.let { runCatching { panel.removeComponent(it) } }
        strip = null
        searchField = null
        hideEntryBtn = null
        hideKindBtn = null
        showHiddenBox = null
    }

    /** Everything that changes what we hide, independent of what the game has drawn. */
    private fun filterInputs(): String =
        "${IntelPrefs.revision}|${EntryHides.revision}|${ViewState.searchText}|${ViewState.showHidden}"

    /**
     * Asks the game for a fresh, complete row list (keeping the scroll position), after first
     * dropping the selection if the selected entry is about to be hidden, so the description pane
     * does not keep showing an entry that is no longer in the list.
     */
    private fun refreshFromGame(panel: UIPanelAPI, list: Any) {
        val selected = selectedIntel(panel)
        if (selected != null && (shouldHide(selected) || !IntelRules.matchesSearch(selected, ViewState.searchText))) {
            runCatching { panel.invoke("selectItem", null) }
        }
        pendingScrollY = runCatching { list.invoke("getScroller")?.invoke("getYOffset") as? Float }.getOrNull()
        panel.invoke("updateIntelList", true)
    }

    /** The intel tab is no longer open: forget the panel so the next opening injects afresh. */
    fun notifyTabClosed() {
        if (boundPanel == null && boundList == null) return
        boundPanel = null
        boundList = null
        boundTags = null
        lastSignature = ""
        strip = null
        searchField = null
        hideEntryBtn = null
        hideKindBtn = null
        showHiddenBox = null
        stripHiddenForLargeDesc = false
        stripRebuildRequested = false
        gestureLayer = null
        CustomizePanel.forget()
        ViewState.customizeOpen = false      // closing the tab closes the window too
    }

    /** Called by the injector when a frame's processing threw. Logged a handful of times, then quiet. */
    fun reportFailure(t: Throwable) {
        failureCount++
        if (failureCount <= 5) log.error("Intel Renewed: intel screen processing failed (${failureCount}/5 logged).", t)
    }

    /** Ask for the filter to be re-applied on the next frame (after a preference change). */
    fun invalidate() {
        lastSignature = ""
    }

    // --- Binding -------------------------------------------------------------------------------

    private fun bind(panel: UIPanelAPI, list: Any) {
        boundPanel = panel
        boundList = list
        boundTags = null
        typedText = ViewState.searchText
        lastSignature = ""
        strip = null
        searchField = null
        hideEntryBtn = null
        hideKindBtn = null
        showHiddenBox = null
        CustomizePanel.forget()
        lastInputs = filterInputs()
        pendingScrollY = null
        stripHiddenForLargeDesc = false
        stripRebuildRequested = false
        gestureLayer = null
        IrDebug.dumpTree(panel, "EventsPanel")
        runCatching { injectGestureLayer(panel) }
            .onFailure { log.error("Intel Renewed: could not add the right-click hiding layer.", it) }
        runCatching { injectStrip(panel) }.onFailure { log.error("Intel Renewed: could not add the search strip.", it) }
        if (ViewState.customizeOpen) CustomizePanel.open(panel)
    }

    // --- Signature -----------------------------------------------------------------------------

    private fun signature(list: Any, tags: Any?): String {
        val items = runCatching { list.invoke("getItems") as? List<*> }.getOrNull() ?: emptyList<Any>()
        var identity = 0L
        for (it in items) identity = identity * 31 + System.identityHashCode(it)
        val selected = runCatching { (tags?.invoke("getSelected") as? Collection<*>)?.size }.getOrNull() ?: -1
        // The game also rebuilds the category bar on its own, without touching the row list (selecting
        // an entry does it). Every rebuild makes new button records, so the last one tells ours from
        // the game's: without it the game's bar, hidden categories included, stayed on screen.
        val bar = runCatching { tags?.invoke("getLastAddedTag") }.getOrNull()
        val barIds = runCatching { (tags?.invoke("getAllTags") as? Collection<*>)?.size }.getOrNull() ?: -1
        return "${items.size}|$identity|${IntelPrefs.revision}|${EntryHides.revision}|" +
            "${ViewState.searchText}|${ViewState.showHidden}|$selected|${System.identityHashCode(bar)}|$barIds"
    }

    // --- Filtering -----------------------------------------------------------------------------

    private fun shouldHide(intel: IntelInfoPlugin): Boolean =
        !ViewState.showHidden && IntelRules.isHiddenContent(intel)

    private fun applyFilter(panel: UIPanelAPI, list: Any, tags: Any?) {
        val items = runCatching { list.invoke("getItems") as? List<*> }.getOrNull() ?: return
        val query = ViewState.searchText
        val toRemove = ArrayList<Any>()
        for (item in items) {
            if (item == null) continue
            val intel = intelOfItem(item) ?: continue
            if (shouldHide(intel) || !IntelRules.matchesSearch(intel, query)) toRemove.add(item)
        }
        if (toRemove.isNotEmpty()) {
            runCatching {
                // Closing the gaps puts every row back one by one. Before the layout is switched on
                // again, or each of them lays out the whole list.
                list.invoke("suspendRecompute")
                try {
                    for (item in toRemove) list.invoke("removeItem", item)
                    list.invoke("collapseEmptySlots", true)
                } finally {
                    list.invoke("resumeRecompute")
                }
            }.onFailure { log.error("Intel Renewed: could not remove rows from the intel list.", it) }
        }
        runCatching { pruneMapIcons(panel) }.onFailure { log.warn("Intel Renewed: could not prune map icons.", it) }

        if (tags != null && needsBarRebuild()) {
            val counted = IntelRules.listableIntel().filter { !shouldHide(it) }
            TagBar.rebuild(tags, counted)
        }
    }

    private fun needsBarRebuild(): Boolean =
        !IntelPrefs.nothingHidden() || IntelPrefs.hideEmptyCategories || EntryHides.count() > 0

    /** A list item is the button wrapping a row; the row knows its entry. */
    private fun intelOfItem(item: Any): IntelInfoPlugin? {
        (runCatching { item.invoke("getInfo") }.getOrNull() as? IntelInfoPlugin)?.let { return it }
        val row = runCatching { item.invoke("getButtonPanel") }.getOrNull() ?: return null
        return runCatching { row.invoke("getInfo") }.getOrNull() as? IntelInfoPlugin
    }

    /** The map draws an icon for every entity in its intel-icon list; each carries its entry. */
    private fun pruneMapIcons(panel: UIPanelAPI) {
        val mapHolder = panel.invoke("getMap") ?: return
        val map = mapHolder.invoke("getMap") ?: return
        val entities = map.invoke("getIntelData") as? List<*> ?: return
        if (entities.isEmpty()) return
        val query = ViewState.searchText
        for (ent in ArrayList(entities)) {
            if (ent == null) continue
            val custom = runCatching { ent.invoke("getCustomData") as? Map<*, *> }.getOrNull() ?: continue
            val data = custom["intelIconData"] ?: continue
            val intel = runCatching {
                data.getFieldsMatching(type = IntelInfoPlugin::class.java).firstOrNull()?.get(data)
            }.getOrNull() as? IntelInfoPlugin ?: continue
            if (shouldHide(intel) || !IntelRules.matchesSearch(intel, query)) {
                runCatching { map.invoke("removeIntelData", data) }
            }
        }
    }

    private fun findTags(panel: UIPanelAPI): Any? =
        findDescendant(panel) { it.hasMethod("getAllTags") && it.hasMethod("addLineBreakToCurrentGroup") }

    // --- Selected entry ------------------------------------------------------------------------

    fun selectedIntel(panel: UIPanelAPI): IntelInfoPlugin? =
        runCatching { panel.invoke("getSelectedRow")?.invoke("getInfo") as? IntelInfoPlugin }.getOrNull()

    /** The display name for the kind of [intel], from the titles of every listed entry of that kind. */
    fun kindNameFor(intel: IntelInfoPlugin): String {
        val id = IntelKinds.kindId(intel)
        val titles = IntelRules.listableIntel().filter { IntelKinds.kindId(it) == id }.map { IntelKinds.title(it) }
        return IntelKinds.kindName(if (titles.isEmpty()) listOf(IntelKinds.title(intel)) else titles)
    }

    fun toggleKindHidden(intel: IntelInfoPlugin) {
        val id = IntelKinds.kindId(intel)
        IntelPrefs.setKindHidden(id, kindNameFor(intel), !IntelPrefs.isKindHidden(id))
        runCatching { playSound("ui_button_pressed") }
    }

    fun toggleEntryHidden(intel: IntelInfoPlugin) {
        EntryHides.setHidden(intel, !EntryHides.isHidden(intel))
        runCatching { playSound("ui_button_pressed") }
    }

    // --- Right-click hiding on the rows ---------------------------------------------------------

    /**
     * A transparent layer over the whole intel screen that watches for the two hiding gestures on a
     * row: **Shift + right-click** hides (or unhides) that one entry, **Ctrl + right-click** hides
     * (or unhides) every entry of the same kind.
     *
     * This is the only way in while an entry that draws its own big panel takes the strip's place,
     * which is why it exists. It draws nothing and consumes an event only when one of its own two
     * gestures actually lands on a row, so plain clicking, hovering and tooltips behave as usual.
     */
    private fun injectGestureLayer(panel: UIPanelAPI) {
        val w = panel.position.width
        val h = panel.position.height
        gestureLayer = panel.CustomPanel(w, h) { plugin ->
            plugin.onClick { event ->
                if (!event.isRMBDownEvent) return@onClick
                if (!IrSettings.rightClickHiding) return@onClick
                if (ViewState.customizeOpen) return@onClick          // the modal owns input while open
                val ctrl = event.isCtrlDown
                val shift = event.isShiftDown
                if (!ctrl && !shift) return@onClick
                val intel = intelUnderCursor(event.x.toFloat(), event.y.toFloat()) ?: return@onClick
                if (ctrl) toggleKindHidden(intel) else toggleEntryHidden(intel)
                event.consume()
            }
        }.apply { position.inTL(0f, 0f) }
    }

    /** The entry whose row is under (x, y), or null when the cursor is outside the list. */
    private fun intelUnderCursor(x: Float, y: Float): IntelInfoPlugin? {
        val list = boundList ?: return null
        val listComp = list as? UIComponentAPI ?: return null
        // Rows scrolled out of the viewport keep their coordinates, so clip to the list first.
        if (x < listComp.left || x > listComp.right || y < listComp.bottom || y > listComp.top) return null
        val items = runCatching { list.invoke("getItems") as? List<*> }.getOrNull() ?: return null
        for (item in items) {
            val comp = item as? UIComponentAPI ?: continue
            if (x >= comp.left && x <= comp.right && y >= comp.bottom && y <= comp.top) return intelOfItem(item)
        }
        return null
    }

    // --- The strip over the map ----------------------------------------------------------------

    /**
     * Two short rows in the map's top-right corner, next to the game's own STARSCAPE / SHOW FUEL
     * RANGE buttons: search + Customize, then Hide entry / Hide kind / Show hidden.
     */
    private fun injectStrip(panel: UIPanelAPI) {
        val mapComp = panel.invoke("getMap") as? UIComponentAPI ?: return
        val base = Misc.getBasePlayerColor()
        val bg = Misc.getDarkPlayerColor()
        val bright = Misc.getBrightPlayerColor()

        // Leave the game's own STARSCAPE / SHOW FUEL RANGE buttons alone: start right of them.
        var gameButtonsRight = 0f
        forEachDescendant(mapComp) { c ->
            val t = runCatching { c.invoke("getText") as? String }.getOrNull()
            if (t != null && (t.contains("fuel", true) || t.contains("starscape", true))) {
                gameButtonsRight = maxOf(gameButtonsRight, c.right)
            }
        }
        val occupiedRight = if (gameButtonsRight > 0f) gameButtonsRight else mapComp.left + 300f

        val stripY = (panel.top - mapComp.top).coerceAtLeast(0f) + 6f

        // Collapsed: nothing but a small tab in the corner that brings the strip back.
        if (IntelPrefs.stripCollapsed) {
            val tabW = 30f
            val tabH = ROW_H + 2f * STRIP_PAD
            strip = panel.CustomPanel(tabW, tabH) { plugin ->
                plugin.renderBelow { alpha -> drawStripBackground(plugin.left, plugin.bottom, plugin.right, plugin.top, alpha) }
                plugin.onClick { e -> if (e.isLMBDownEvent || e.isRMBDownEvent) e.consume() }
                plugin.onScroll { e -> e.consume() }
                val expand = Button("<", bright, bg, width = tabW - 2f * STRIP_PAD, height = ROW_H, font = Font.VICTOR_14) {
                    position.inTL(STRIP_PAD, STRIP_PAD)
                    onClick { IntelPrefs.stripCollapsed = false; stripRebuildRequested = true }
                }
                (expand as UIComponentAPI).Tooltip(TooltipMakerAPI.TooltipLocation.BELOW, 260f) {
                    addPara("Show the Intel Renewed search box and hide buttons again.", 0f)
                }
            }.apply { position.inTL(mapComp.right - 8f - tabW - panel.left, stripY) }
            return
        }

        val available = mapComp.right - occupiedRight - 16f
        val w = minOf(560f, available).coerceAtLeast(300f)
        val h = ROW_H * 2f + STRIP_PAD * 3f
        val leftScreen = mapComp.right - 8f - w

        strip = panel.CustomPanel(w, h) { plugin ->
            plugin.renderBelow { alpha -> drawStripBackground(plugin.left, plugin.bottom, plugin.right, plugin.top, alpha) }
            // Keep clicks and wheel scrolls off the map underneath.
            plugin.onClick { e -> if (e.isLMBDownEvent || e.isRMBDownEvent) e.consume() }
            plugin.onScroll { e -> e.consume() }

            val pad = STRIP_PAD
            val inner = w - 2f * pad
            val row1 = pad
            val row2 = pad + ROW_H + pad

            // Row 1: "Search" label, the box, Customize, and the collapse tab.
            val labelW = 52f
            val customizeW = 104f
            val collapseW = 22f
            val gap = 6f
            Text("Search:", Font.VICTOR_14) { position.inTL(pad, row1 + 3f) }
            val fieldW = inner - labelW - customizeW - collapseW - 3f * gap
            searchField = TextField(fieldW, ROW_H, Font.VICTOR_14) {
                position.inTL(pad + labelW + gap, row1)
                text = ViewState.searchText
            }
            Button("Customize", bright, bg, width = customizeW, height = ROW_H, font = Font.VICTOR_14) {
                position.inTL(pad + labelW + gap + fieldW + gap, row1)
                onClick { CustomizePanel.toggle(panel) }
            }
            val collapse = Button(">", base, bg, width = collapseW, height = ROW_H, font = Font.VICTOR_14) {
                position.inTL(pad + labelW + gap + fieldW + gap + customizeW + gap, row1)
                onClick { IntelPrefs.stripCollapsed = true; stripRebuildRequested = true }
            }
            (collapse as UIComponentAPI).Tooltip(TooltipMakerAPI.TooltipLocation.BELOW, 260f) {
                addPara("Tuck this strip away into a small corner tab. Handy when another mod's entry " +
                    "draws over this part of the screen. The tab brings it back.", 0f)
            }

            // Row 2: act on the selected entry, and the momentary reveal.
            // Each button has room for the longer of the texts it can show.
            val (buttonFont, widths) = buttonRow(inner - 2f * gap,
                listOf(TEXT_UNHIDE_ENTRY, TEXT_UNHIDE_KIND, TEXT_SHOW_HIDDEN))
            val (entryW, kindW, showW) = widths
            hideEntryBtn = Button(TEXT_HIDE_ENTRY, base, bg, width = entryW, height = ROW_H, font = buttonFont) {
                position.inTL(pad, row2)
                onClick { selectedIntel(panel)?.let { toggleEntryHidden(it) } }
            }
            (hideEntryBtn as UIComponentAPI).Tooltip(TooltipMakerAPI.TooltipLocation.BELOW, 300f) {
                addPara("Hides only the entry selected in the list, in this save. " +
                    "Turn on Show hidden to see it again and press the button once more to bring it back.", 0f)
                addPara("Shortcut: Shift + right-click any row in the list.", Misc.getGrayColor(), 4f)
            }
            hideKindBtn = Button(TEXT_HIDE_KIND, base, bg, width = kindW, height = ROW_H, font = buttonFont) {
                position.inTL(pad + entryW + gap, row2)
                onClick { selectedIntel(panel)?.let { toggleKindHidden(it) } }
            }
            (hideKindBtn as UIComponentAPI).Tooltip(TooltipMakerAPI.TooltipLocation.BELOW, 300f) {
                addPara("Hides every entry of the same kind as the selected one - every Trait Suggestion, " +
                    "every Simulator Update - now and in every other save. Undo it here or in Customize.", 0f)
                addPara("Shortcut: Ctrl + right-click any row in the list.", Misc.getGrayColor(), 4f)
            }
            showHiddenBox = AreaCheckbox(TEXT_SHOW_HIDDEN, base, bg, bright, showW, ROW_H, font = buttonFont) {
                position.inTL(pad + entryW + gap + kindW + gap, row2)
                isChecked = ViewState.showHidden
                onClick { ViewState.showHidden = isChecked }
            }
            (showHiddenBox as UIComponentAPI).Tooltip(TooltipMakerAPI.TooltipLocation.BELOW, 300f) {
                addPara("Shows the hidden entries again while this is on, so you can select one and unhide it.", 0f)
            }
            lastHideEntryText = TEXT_HIDE_ENTRY
            lastHideKindText = TEXT_HIDE_KIND
        }.apply {
            position.inTL(leftScreen - panel.left, stripY)
        }
    }

    /**
     * The font and the widths for a row of buttons with [texts], [total] wide without the gaps. With the
     * game's UI scaling turned up the strip is narrow, and the texts then get the small font the game's
     * own buttons over the map have. Equal widths if every text fits, else room by the length of the text.
     */
    private fun buttonRow(total: Float, texts: List<String>): Pair<Font, List<Float>> {
        fun needs(font: Font) = texts.map {
            Global.getSettings().computeStringWidth(it, getFontPath(font)) + BUTTON_TEXT_PAD
        }
        val font = if (needs(Font.VICTOR_14).sum() <= total) Font.VICTOR_14 else Font.VICTOR_10
        val needed = needs(font)
        val equal = total / texts.size
        if (needed.max() <= equal) return font to texts.map { equal }
        val spare = (total - needed.sum()) / texts.size
        return font to needed.map { it + spare }
    }

    private fun drawStripBackground(l: Float, b: Float, r: Float, t: Float, alpha: Float) {
        GL11.glColor4f(0f, 0f, 0f, 0.6f * alpha)
        GL11.glRectf(l, b, r, t)
        val c = IrSettings.borderColor
        GL11.glColor4f(c.red / 255f, c.green / 255f, c.blue / 255f, 0.8f * alpha)
        drawBorder(l, t, r, b)
    }

    /** Enables the two Hide buttons only with a selected entry, and words them for its state. */
    private fun updateStripButtons(panel: UIPanelAPI) {
        val entryBtn = hideEntryBtn ?: return
        val kindBtn = hideKindBtn ?: return
        val sel = selectedIntel(panel)
        val enabled = sel != null
        // Only on a change: the game's setEnabled(false) marks the button's hover state as unknown,
        // so the next mouse move over it counts as a fresh hover and plays the hover sound. Done every
        // frame, that sound repeated for as long as the cursor moved over a disabled button.
        runCatching {
            if (entryBtn.isEnabled != enabled) entryBtn.isEnabled = enabled
            if (kindBtn.isEnabled != enabled) kindBtn.isEnabled = enabled
        }
        val entryText = if (sel != null && EntryHides.isHidden(sel)) TEXT_UNHIDE_ENTRY else TEXT_HIDE_ENTRY
        val kindText = if (sel != null && IntelPrefs.isKindHidden(IntelKinds.kindId(sel))) TEXT_UNHIDE_KIND else TEXT_HIDE_KIND
        if (entryText != lastHideEntryText) { lastHideEntryText = entryText; runCatching { entryBtn.text = entryText } }
        if (kindText != lastHideKindText) { lastHideKindText = kindText; runCatching { kindBtn.text = kindText } }
        showHiddenBox?.let { box -> if (box.isChecked != ViewState.showHidden) runCatching { box.isChecked = ViewState.showHidden } }
    }

    /** Width of the strip, so the Customize window can avoid it. */
    fun stripWidth(): Float = strip?.width ?: 0f

    /** Visits every component under [root], depth first. */
    private fun forEachDescendant(root: UIComponentAPI, visit: (UIComponentAPI) -> Unit) {
        visit(root)
        if (root is UIPanelAPI) {
            for (child in runCatching { root.getChildrenCopy() }.getOrDefault(emptyList())) forEachDescendant(child, visit)
        }
    }
}
