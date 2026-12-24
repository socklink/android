package sols.sync.agent.core

/** What became of a step. */
sealed interface Done {
    data object Yes : Done

    /** It was done, but the screen didn't show what it should have. */
    data class Unseen(val why: String) : Done
    data class No(val why: String) : Done
    data class Unclear(val question: String, val options: List<String>, val words: String) : Done
    data object Refused : Done
}

/**
 * Carries out the steps of a plan one at a time: finds what a step is about, does it, watches the
 * screen until it shows the expected effect, and tries the next best way when it doesn't.
 */
class Runner(
    private val desktop: Desktop,
    private val brain: Brain,
    private val approver: Approver,
    private val emit: (AgentEvent) -> Unit,
    /** Suspends for as long as the task is paused. */
    private val gate: suspend () -> Unit,
    private val pause: suspend (Long) -> Unit,
) {
    private var ids = 0L

    /** Set when something was clicked that is only called differently: what was asked for, and its name. */
    var instead: Pair<String, String>? = null
        private set
    private var actions = 0

    /** To be called for each request. */
    fun start() {
        actions = 0
        instead = null
    }

    val exhausted get() = actions >= MAX_ACTIONS

    /** Does all of [plan]. Stops at the first step that doesn't work. */
    suspend fun run(plan: Plan, task: Task): Done {
        instead = null
        var last: Done = Done.Yes
        for (step in plan.steps) {
            last = run(step, task)
            if (last is Done.Unseen && (step.must || step.expect is Expect.Front || step === plan.steps.last())) return last
            if (last != Done.Yes && last !is Done.Unseen) return last
        }
        if (plan.proof == Expect.Nothing) return last
        val now = watch(task, null, plan.proof, PROOF_WAIT)
        return if (now == false) Done.Unseen("the screen doesn't show it") else Done.Yes
    }

    suspend fun run(step: Step, task: Task): Done {
        var result = once(step, task)
        if (result !is Done.No && result !is Done.Unseen) return result
        for (other in step.orElse) {
            if (exhausted) break
            result = run(other, task)
            if (result != Done.Yes && result !is Done.Unseen) break
        }
        return result
    }

    private suspend fun once(step: Step, task: Task): Done {
        if (step.call.tool in setOf(Tool.CLICK, Tool.TYPE_TEXT, Tool.PRESS_KEY, Tool.OPEN_APP)) look(task)
        step.unless?.let { (button, trouble) ->
            val there = Grounding.find(Target(button, exact = true), task.seen?.elements.orEmpty().filter { it.enabled })
            if (there is Grounding.Found.Sure) return Done.No(trouble)
        }
        return when (step.call.tool) {
            Tool.CLICK -> click(step, task)
            Tool.TYPE_TEXT -> type(step, task)
            Tool.OPEN_APP -> openApp(step, task)
            else -> effect(act(step.call, task), step, task)
        }
    }

    // ── Doing ────────────────────────────────────────────────────────────────

    /** One call to the computer, told to whoever is watching and written down. */
    suspend fun act(call: ToolCall, task: Task): ToolResult {
        gate()
        actions++
        val before = task.seen
        val id = ++ids
        emit(AgentEvent.StepStarted(id, call.title(before), if (call.tool == Tool.RUN_COMMAND) call.arg("command") else ""))
        val result = desktop.perform(call, before, approver)
        if (call.tool.changesScreen) earlier = before.also { task.seen = null }
        emit(
            AgentEvent.StepFinished(
                id, result.ok, if (result.ok) call.done(before) else call.title(before), result.text, result.image, result.refused
            )
        )
        if (result.ok && call.tool.informs) task.info = result.text
        val said = result.text.replace(Regex("\\s+"), " ").take(200)
        task.steps += if (result.ok) call.done(before) + if (call.tool.informs) " → $said" else "" else "${call.title(before)} FAILED: $said"
        return result
    }

    /** The screen before the last action. */
    private var earlier: Observation? = null

    private suspend fun effect(result: ToolResult, step: Step, task: Task): Done {
        if (result.refused) return Done.Refused
        if (!result.ok) return Done.No(result.text.trimEnd('.').ifBlank { "the computer refused" })
        if (!step.call.tool.changesScreen || step.expect == Expect.Nothing) return Done.Yes
        return when (watch(task, earlier, step.expect, limit(step))) {
            true -> Done.Yes
            // It can't be told, so the computer's word has to do; except where that isn't enough.
            null -> if (step.must) Done.Unseen("I can't see whether it is the right one") else Done.Yes
            false -> Done.Unseen("nothing on the screen changed").also { task.steps += "(the screen didn't change as expected)" }
        }
    }

    private fun limit(step: Step) = when {
        step.call.tool == Tool.OPEN_APP || step.call.tool == Tool.OPEN -> APP_WAIT
        step.expect == Expect.Elsewhere || step.expect == Expect.Left -> PAGE_WAIT
        else -> REACTION_WAIT
    }

    // ── Watching ─────────────────────────────────────────────────────────────

    /** The screen as it is now, if it isn't known. A window that is just appearing gets a moment. */
    suspend fun look(task: Task, picture: Boolean = false): Observation {
        task.seen?.takeIf { !picture || it.image != null }?.let { return it }
        var now = desktop.observe(picture)
        var tries = 0
        while (now.blank && now.image == null && tries++ < 4) {
            pause(300)
            now = desktop.observe(picture)
        }
        task.seen = now
        return now
    }

    /** Looks until [expect] is met or [limit] milliseconds have passed. Null when it can't be told. */
    private suspend fun watch(task: Task, before: Observation?, expect: Expect, limit: Long): Boolean? {
        var waited = 0L
        var moved: Boolean? = null
        while (true) {
            val now = desktop.observe()
            task.seen = now
            var met = expect.met(before, now)
            // Pictures are compared with the one before, so a change is only seen once.
            if (now.elements.isEmpty() && now.changed == true) moved = true
            if (met != true && moved == true && (met == null || expect == Expect.Reaction || expect == Expect.Field)) met = true
            if (met == true) {
                if (expect !is Expect.Nothing) settle(task)
                return true
            }
            // A look with a picture takes long by itself.
            if (waited >= if (now.image != null) limit / 2 else limit) return met
            pause(POLL)
            waited += POLL
        }
    }

    /** Lets a window finish drawing, so that the next step doesn't meet half of it. */
    private suspend fun settle(task: Task) {
        repeat(3) {
            val last = task.seen ?: return
            if (last.image != null) return
            pause(SETTLE)
            val now = desktop.observe()
            task.seen = now
            if (now.elements.size == last.elements.size && now.title == last.title) return
        }
    }

    // ── Apps ─────────────────────────────────────────────────────────────────

    private suspend fun openApp(step: Step, task: Task): Done {
        val asked = step.call.arg("name")
        var result = act(ToolCall.of(Tool.OPEN_APP, "name" to (NICKNAMES[asked.trim().lowercase()] ?: asked)), task)
        var name = asked
        if (!result.ok && result.installed.isNotEmpty()) {
            name = (if (step.orElse.isEmpty()) closest(asked, result.installed) else null) ?: return Done.No("there is no app called $asked on the computer")
            result = act(ToolCall.of(Tool.OPEN_APP, "name" to name), task)
        }
        val opened = result.text.removePrefix("Opened ").trim()
        return effect(result, Step(step.call, expect = Expect.Front(listOf(asked, name, opened, NICKNAMES[asked.trim().lowercase()].orEmpty()))), task)
            // A window can come up under a name nobody would guess.
            .let { if (it is Done.Unseen && task.seen?.isElsewhereThan(earlier) == true) Done.Yes else if (it is Done.Unseen) Done.Unseen("$name didn't come to the front") else it }
    }

    /** The installed app somebody means by a name it doesn't have. */
    private suspend fun closest(asked: String, installed: List<String>): String? {
        installed.map { it to Names.fit(asked, it) }.filter { it.second >= 0.7 }.maxByOrNull { it.second }?.let { return it.first }
        var best: Pair<String, Double>? = null
        for (some in installed.chunked(Brain.MAX_OPTIONS)) {
            think()
            val likely = brain.weigh(Question("Apps on a computer.", "Which of these apps is meant by \"$asked\"?", some))
            val at = likely.indices.maxByOrNull { likely[it] } ?: continue
            if (likely[at] > (best?.second ?: 0.6)) best = some[at] to likely[at]
        }
        return best?.first
    }

    // ── Clicking ─────────────────────────────────────────────────────────────

    /** Something found on the screen: an element, or a place in the picture. */
    private sealed interface Place {
        class On(val element: Element) : Place
        class At(val spot: Spot, val name: String? = null) : Place
    }

    private suspend fun click(step: Step, task: Task): Done {
        val target = step.target ?: return Done.No("there was nothing to click")
        val place = when (val found = locate(target, task)) {
            is Located.Here -> found.place
            is Located.Several -> return Done.Unclear("Which one do you mean: ${found.names.dropLast(1).joinToString()} or ${found.names.last()}?", found.names, target.words)
            Located.Nowhere -> return Done.No("I couldn't find “${target.words}” on the screen")
        }
        val element = (place as? Place.On)?.element
        if (target.state.isNotEmpty() && element?.value == target.state) {
            task.steps += "${Names.shown(element.name)} was already ${target.state}"
            return Done.Yes
        }
        val items = setOf("cell", "row", "icon", "tree item")
        val kind = step.call.arg("kind").ifEmpty { if (target.opens && (element == null || element.role in items)) "double" else "" }
        val first = press(place, target, kind, step, task)
        if (!target.opens || first == Done.Yes || first == Done.Refused || kind == "double" && element == null) return first
        // A list may open things with one click, with two, or only with the keyboard.
        look(task)
        val again = (Grounding.find(target, task.seen?.elements.orEmpty()) as? Grounding.Found.Sure)?.element ?: return first
        if (kind != "double") press(Place.On(again), target, "double", step, task).let { if (it == Done.Yes) return it }
        press(Place.On(again), target, "", Step(step.call, target, Expect.Nothing), task)
        return effect(act(ToolCall.of(Tool.PRESS_KEY, "key" to "Enter"), task), Step(ToolCall.of(Tool.PRESS_KEY), null, step.expect), task)
    }

    private suspend fun press(place: Place, target: Target, kind: String, step: Step, task: Task): Done {
        var result = act(call(place, target, kind), task)
        if (!result.ok && !result.refused && place is Place.On) {
            // The app didn't let itself be pressed, or drew the element anew. Look again, then use its place on the screen.
            look(task)
            val again = (Grounding.find(target.copy(words = Names.shown(place.element.name)), task.seen?.elements.orEmpty()) as? Grounding.Found.Sure)?.element
            if ("no longer" in result.text && again != null) result = act(call(Place.On(again), target, kind), task)
            if (!result.ok && !result.refused) {
                val spot = read(Names.shown(place.element.name), target.where, task)
                if (spot != null) result = act(call(Place.At(spot), target, kind), task)
            }
        }
        val before = earlier
        val done = effect(result, step, task)
        if (place !is Place.On || kind.isNotEmpty() || !result.ok || done != Done.Yes && done !is Done.Unseen) return done
        if (!missed(place.element, before, task.seen, done)) return done
        // The app said yes, but it was not that: click where it can be seen instead.
        task.steps += "(that didn't open ${Names.shown(place.element.name)})"
        val spot = read(Names.shown(place.element.name), "", task) ?: return Done.Unseen("nothing on the screen changed")
        return effect(act(call(Place.At(spot), target, kind), task), step, task)
    }

    /** Whether pressing [element] had another effect than it should: another item got selected, or its page didn't open. */
    private fun missed(element: Element, before: Observation?, now: Observation?, done: Done): Boolean {
        if (before == null || now == null || now.elements.isEmpty() || now.app != before.app || now.title != before.title) return false
        fun Observation.selected() = elements.filter { it.role == element.role && it.value == "selected" }.map { it.name }
        val other = now.selected().let { it.isNotEmpty() && it != before.selected() && element.name !in it }
        if (other) return true
        if (element in Grounding.pages(before.elements)) {
            fun Observation.content() = (elements - Grounding.pages(elements).toSet()).map { it.role to it.name }
            return now.content() == before.content()
        }
        return done is Done.Unseen && element.role in LISTED
    }

    private fun call(place: Place, target: Target, kind: String) = when (place) {
        is Place.On -> ToolCall.of(Tool.CLICK, "element" to place.element.id.toString(), "kind" to kind)
        is Place.At -> ToolCall.of(Tool.CLICK, "target" to (place.name ?: target.words), "x" to place.spot.x.toString(), "y" to place.spot.y.toString(), "kind" to kind)
    }

    // ── Finding ──────────────────────────────────────────────────────────────

    private sealed interface Located {
        class Here(val place: Place) : Located
        class Several(val names: List<String>) : Located
        data object Nowhere : Located
    }

    /**
     * From what is certain and quick to what is a guess and slow: the names on the screen, the model
     * choosing among similar ones, words read from a picture, then opening menus or scrolling, and
     * at last the model pointing at the picture.
     */
    private suspend fun locate(target: Target, task: Task): Located {
        look(task)
        here(target, task)?.let { return it }
        val described = task.seen?.elements?.isNotEmpty() == true
        // Things that open are in the list; the same word elsewhere, as in a path, is not the thing.
        if (!(target.opens && described)) read(target.words, target.where, task)?.let { return Located.Here(Place.At(it)) }
        if (!target.explore && !target.exact && !target.opens && described) alike(target, task)?.let { return it }
        if (target.explore && described) explore(target, task)?.let { return it }
        if (described) scrollTo(target, task)?.let { return it }
        // A window that names its things and doesn't have this one: a guess would click something else.
        val unnamed = task.seen?.elements.orEmpty().any { it.enabled && !it.passive && !it.editable && it.name.isBlank() }
        if (target.exact || described && (target.explore || target.opens || !unnamed)) return Located.Nowhere
        think()
        look(task, picture = true)
        val spot = desktop.point(target.words, target.where, guess = true)
        return if (spot != null) Located.Here(Place.At(spot)) else Located.Nowhere
    }

    private suspend fun here(target: Target, task: Task): Located? {
        val found = Grounding.find(target, task.seen?.elements.orEmpty())
        if (found is Grounding.Found.Sure) return Located.Here(Place.On(found.element))
        if (found !is Grounding.Found.Unsure) return null
        val names = found.elements.map { Names.shown(it.name) }
        if (target.exact) return if (found.elements.size > 1) Located.Several(names) else null
        think()
        val likely = brain.weigh(Question("Window in front: ${task.seen?.window}", "Which of these is \"${target.words}\"?", found.elements.map { "${it.role} \"${Names.shown(it.name)}\"" }))
        val best = likely.indices.maxByOrNull { likely[it] } ?: return null
        return if (likely[best] >= SAME) Located.Here(Place.On(found.elements[best])) else null
    }

    /** Where the exact words can be read on the screen, for what an app doesn't report. */
    private suspend fun read(words: String, where: String, task: Task): Spot? {
        if (words.count(Char::isLetterOrDigit) < 2) return null
        look(task, picture = true)
        if (task.seen?.image == null) return null
        return desktop.point(words, where, guess = false) ?: Names.core(words).takeIf { it.length > 2 && it != words }?.let { desktop.point(it, where, guess = false) }
    }

    /** "the gear" is called "Settings" here. */
    private suspend fun alike(target: Target, task: Task): Located? {
        val options = task.seen?.elements.orEmpty().filter { it.enabled && !it.passive && it.role != "cell" && it.name.count(Char::isLetter) > 2 }
            .distinctBy { Names.squash(it.name) }.take(Brain.MAX_OPTIONS)
        if (options.isEmpty()) return null
        think()
        val likely = brain.weigh(Question("Window in front: ${task.seen?.window}", "Which of these is meant by \"${target.words}\"?", options.map { "${it.role} \"${Names.shown(it.name)}\"" }))
        val best = likely.indices.maxByOrNull { likely[it] } ?: return null
        if (likely[best] < SURELY) return null
        instead = target.words to Names.shown(options[best].name)
        return Located.Here(Place.On(options[best]))
    }

    private suspend fun scrollTo(target: Target, task: Task): Located? {
        repeat(MAX_SCROLLS) {
            val before = task.seen
            if (!act(ToolCall.of(Tool.SCROLL, "direction" to "down", "amount" to "8"), task).ok) return null
            pause(SETTLE)
            val now = look(task)
            here(target, task)?.let { return it }
            if (now.differsFrom(before) != true) return null
        }
        return null
    }

    /** Something behind [way] that may be what is looked for. */
    private class Candidate(val way: Element, val name: String)

    /**
     * Opens what most likely leads to [target], one after the other, and goes back when it wasn't
     * there. The model only ranks the ways; it can be wrong a few times without harm. What is only
     * called similarly is kept in mind until the other ways have been looked at.
     */
    private suspend fun explore(target: Target, task: Task): Located? {
        val tried = HashSet<String>()
        val found = ArrayList<Candidate>()
        var fresh: Set<String> = emptySet()
        for (hop in 1..MAX_HOPS) {
            val seen = look(task)
            val all = Grounding.openers(seen.elements).filter { Names.squash(it.name) !in tried }
            // What the last hop brought up comes first.
            val ways = all.filter { it.name in fresh }.ifEmpty { all }
            if (ways.isEmpty()) break
            think()
            val likely = brain.weigh(
                Question("Window in front: ${seen.window}", "Which control has to be clicked first to get to \"${target.words}\"?", ways.map { "${it.role} \"${Names.shown(it.name)}\"" })
            )
            val best = likely.indices.maxByOrNull { likely[it] } ?: break
            val way = ways[best]
            if (likely[best] < if (way.role in ONLY_OPENS) WAY else SURE_WAY) {
                if (fresh.isEmpty()) break
                back(task)
                fresh = emptySet()
                continue
            }
            tried += Names.squash(way.name)
            val before = seen.elements.map { Names.shown(it.name) }.toSet()
            val readBefore = desktop.labels.map { it.first }.toSet()
            val done = press(Place.On(way), Target(Names.shown(way.name)), "", Step(ToolCall.of(Tool.CLICK), expect = Expect.Reaction), task)
            if (done == Done.Refused) return null
            if (done != Done.Yes) continue
            here(target, task)?.let { return it }
            val now = look(task)
            fresh = now.elements.map { it.name }.filter { Names.shown(it) !in before }.toSet()
            val page = way in Grounding.pages(seen.elements) || now.title != seen.title || now.app != seen.app
            val name = if (page) meant(target, before, null, task)
            else {
                look(task, picture = true)
                desktop.point(target.words, target.where, guess = false)?.let { return Located.Here(Place.At(it)) }
                Names.core(target.words).takeIf { it.length > 2 && desktop.point(it, "", guess = false) != null } ?: meant(target, before, readBefore, task)
            }
            if (name != null) {
                found += Candidate(way, name)
                val more = likely.indices.any { it != best && likely[it] >= SURE_WAY / 2 && ways[it].role in ONLY_OPENS }
                if (found.size == 1 && (page || !more)) return named(name, target, task, Names.squash(name) != Names.squash(Names.core(target.words)))
            }
            if (!page && (name != null || fresh.size < 2)) {
                // Only a menu, and not the right one so far.
                back(task)
                fresh = emptySet()
            }
        }
        val chosen = when (found.size) {
            0 -> return null
            1 -> found.single()
            else -> {
                think()
                val likely = brain.weigh(Question("Window in front: ${task.seen?.window}", "Which of these is meant by \"${target.words}\"?", found.map { "${Names.shown(it.way.name)} > ${it.name}" }))
                val best = likely.indices.maxByOrNull { likely[it] } ?: return null
                if (likely[best] < CLEARLY) return Located.Several(found.map { it.name })
                found[best]
            }
        }
        val way = (Grounding.find(Target(Names.shown(chosen.way.name)), look(task).elements) as? Grounding.Found.Sure)?.element ?: return null
        press(Place.On(way), Target(Names.shown(way.name)), "", Step(ToolCall.of(Tool.CLICK), expect = Expect.Reaction), task)
        return named(chosen.name, target, task, true)
    }

    private suspend fun back(task: Task) {
        act(ToolCall.of(Tool.PRESS_KEY, "key" to "Escape"), task)
        pause(SETTLE)
    }

    /** What is called [name] in what is open now. */
    private suspend fun named(name: String, target: Target, task: Task, tell: Boolean): Located? {
        look(task)
        val element = (Grounding.find(Target(name), task.seen?.elements.orEmpty()) as? Grounding.Found.Sure)?.element
        val place = element?.let { Place.On(it) } ?: read(name, "", task)?.let { Place.At(it, name) } ?: return null
        if (tell) instead = target.words to name
        return Located.Here(place)
    }

    /**
     * What came up may use another word: one calculator's "scientific" is "Advanced" in another.
     * Which one is meant is a question a small model answers well. With [readBefore] the text in the
     * picture counts too, for menus that an app doesn't report.
     */
    private suspend fun meant(target: Target, before: Set<String>, readBefore: Set<String>?, task: Task): String? {
        val all = task.seen?.elements.orEmpty()
        if (all.isEmpty()) return null
        val known = all.map { Names.squash(it.name) }.toSet()
        val options = all.filter { Names.shown(it.name) !in before && it.enabled && !it.passive && Names.squash(it.name).isNotEmpty() }.map { Names.shown(it.name) }.ifEmpty {
            if (readBefore == null) emptyList()
            else desktop.labels.map { it.first }.filter { it !in readBefore }.map { it.replace(SHORTCUT, "").replace(BULLET, "").trim() }
                .filter { t -> t.count(Char::isLetter) > 2 && Names.squash(t) !in known }
        }.filter { it.length > 2 }.distinct().take(Brain.MAX_OPTIONS)
        if (options.isEmpty()) return null
        think()
        val likely = brain.weigh(Question("Window in front: ${task.seen?.window}. A menu is open.", "Which of these means the same as \"${target.words}\"?", options))
        val best = likely.indices.maxByOrNull { likely[it] } ?: return null
        return options[best].takeIf { likely[best] >= SURELY }
    }

    // ── Typing ───────────────────────────────────────────────────────────────

    private suspend fun type(step: Step, task: Task): Done {
        val seen = look(task)
        var element: Element? = null
        if (step.target != null) {
            val fields = seen.elements.filter { it.editable && it.enabled }
            val found = Grounding.find(step.target, fields)
            element = (found as? Grounding.Found.Sure)?.element ?: (found as? Grounding.Found.Unsure)?.elements?.first() ?: fields.singleOrNull()
            // A search button only shows its field once it is pressed.
            if (element == null) click(Step(ToolCall.of(Tool.CLICK), step.target, Expect.Field), task).let { if (it is Done.No || it is Done.Refused || it is Done.Unclear) return it }
        } else if (seen.focus == null && !with(Expect) { seen.newField(earlier) }) {
            // Without the focus in a field the text would go nowhere, or worse, work as shortcuts.
            val fields = seen.elements.filter { it.editable && it.enabled }
            element = fields.singleOrNull() ?: if (fields.size > 1) likeliest(fields, step.call.arg("text"), seen) else null
        }
        val call = if (element == null) step.call else step.call.copy(args = step.call.args + ("element" to element.id.toString()))
        val before = task.seen
        val result = effect(act(call, task), step, task)
        if (result !is Done.Unseen) return result
        // A password is never reported back, and some fields change what is typed.
        val now = task.seen
        return if (now?.differsFrom(before) != false || now.focus?.role == "password field") Done.Yes else Done.Unseen("the text didn't arrive")
    }

    private suspend fun likeliest(fields: List<Element>, text: String, seen: Observation): Element {
        think()
        val some = fields.take(Brain.MAX_OPTIONS)
        val likely = brain.weigh(Question("Window in front: ${seen.window}", "Into which field does \"${text.take(80)}\" belong?", some.map { "${it.role} \"${Names.shown(it.name)}\"" }))
        return some[likely.indices.maxByOrNull { likely[it] } ?: 0]
    }

    private fun think() = emit(AgentEvent.Thinking)

    private companion object {
        const val POLL = 250L
        const val SETTLE = 200L
        const val REACTION_WAIT = 1500L
        const val PROOF_WAIT = 1500L
        const val PAGE_WAIT = 4000L
        const val APP_WAIT = 10_000L
        const val MAX_ACTIONS = 40
        const val MAX_HOPS = 4
        const val MAX_SCROLLS = 3

        /** How sure the model has to be that two names mean the same, and that a way is worth a try. */
        const val SAME = 0.45

        /** More likely than all others together, for names that have no word in common. */
        const val SURELY = 0.5

        /** Below this the user is asked. */
        const val CLEARLY = 0.7
        const val WAY = 0.12
        const val SURE_WAY = 0.3

        /** The circle of a choice, as it is read from a picture. */
        val BULLET = Regex("^\\S (?=\\p{Lu})")

        /** Menus show the keys for an item next to it. */
        val SHORTCUT = Regex("(?i)\\b(ctrl|alt|shift|super|meta|f\\d{1,2})( ?\\+ ?\\S+)*$")

        /** What gets selected rather than pressed. */
        val LISTED = setOf("list item", "row", "tab", "tree item", "link")

        /** Pressing these shows something; others may do something. */
        val ONLY_OPENS = setOf("menu", "menu button", "toggle button", "combo box", "tab", "list item", "row")

        /** What people call the apps every computer has. */
        val NICKNAMES = mapOf(
            "browser" to "web browser", "the browser" to "web browser", "internet" to "web browser", "file manager" to "files", "file explorer" to "files",
            "explorer" to "files", "finder" to "files", "notepad" to "text editor", "editor" to "text editor", "calc" to "calculator",
            "command line" to "terminal", "console" to "terminal", "shell" to "terminal", "preferences" to "settings", "system settings" to "settings",
        )
    }
}
