package cz.inknotes.pdf

import java.util.IdentityHashMap

/**
 * Which canvas stroke is which annotation in the PDF, so a save touches only what changed: pages
 * whose strokes are unchanged are skipped, unchanged strokes are kept by annotation name, and
 * only new strokes are converted. Memory is a name per stroke instead of a converted copy of
 * every stroke. Pure Kotlin; [S] is the canvas stroke type.
 */
class NotebookIndex<S : Any> {

    private val names = IdentityHashMap<S, String>()
    /** Per page, the names of InkNotes annotations on disk, in z-order (null: stored without a name). */
    private val onDisk = HashMap<Int, List<String?>>()

    /** Records what was read from the file at open (replaces everything). */
    fun reset(pages: Map<Int, List<Pair<S, String?>>>) {
        names.clear(); onDisk.clear()
        for ((page, list) in pages) {
            onDisk[page] = list.map { it.second }
            for ((s, name) in list) if (name != null) names[s] = name
        }
    }

    fun nameOf(s: S): String? = names[s]

    /** Strokes not stored in the file yet (new, or edited, since the last successful save). */
    fun unsaved(strokes: List<S>): List<S> = strokes.filter { it !in names }

    class PagePlan<S>(val page: Int, val strokes: List<S>, val items: List<PdfInk.Item>)

    /**
     * The pages to write for [strokes] (in z-order). With [allPages], every page that has or had
     * strokes is written (a conflict copy must hold the complete document).
     */
    fun plan(
        strokes: List<S>,
        pageOf: (S) -> Int,
        convert: (S, Int) -> PdfInk.PageStroke,
        allPages: Boolean = false,
    ): List<PagePlan<S>> {
        val byPage = sortedMapOf<Int, MutableList<S>>()
        for (s in strokes) byPage.getOrPut(pageOf(s)) { ArrayList() } += s
        for (page in onDisk.keys) byPage.getOrPut(page) { ArrayList() }
        return byPage.mapNotNull { (page, list) ->
            val unchanged = !allPages && list.size == onDisk[page]?.size &&
                list.indices.all { i -> names[list[i]].let { it != null && it == onDisk[page]!![i] } }
            if (unchanged) return@mapNotNull null
            PagePlan(page, list, list.map { s ->
                val name = names[s]
                if (name != null) PdfInk.Item.Keep(name) { convert(s, page) } else PdfInk.Item.New(convert(s, page))
            })
        }
    }

    /**
     * A page was inserted at [page]: later pages move up one number, and strokes that were
     * moved down with them ([moved], old to new) keep their annotation names.
     */
    fun insertPage(page: Int, moved: Map<S, S>) {
        val shifted = onDisk.entries.associate { (p, list) -> (if (p >= page) p + 1 else p) to list }
        onDisk.clear(); onDisk.putAll(shifted)
        for ((old, new) in moved) names.remove(old)?.let { names[new] = it }
    }

    /** After a successful save: [written] holds the names of each planned page's strokes. */
    fun commit(plans: List<PagePlan<S>>, written: List<List<String>>, live: List<S>) {
        plans.forEachIndexed { i, plan ->
            val pageNames = written[i]
            plan.strokes.forEachIndexed { j, s -> names[s] = pageNames[j] }
            onDisk[plan.page] = pageNames
            if (pageNames.isEmpty()) onDisk.remove(plan.page)
        }
        val alive = java.util.Collections.newSetFromMap(IdentityHashMap<S, Boolean>()).apply { addAll(live) }
        names.keys.retainAll(alive)
    }
}
