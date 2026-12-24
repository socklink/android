package sols.sync.agent.core

/** What is known when a request is read: the window in front and what was done before. */
class Scene(
    val kind: Kind = Kind.NONE,
    /** The ids of the tools the computer has. */
    val offers: Set<String> = emptySet(),
    /** What "it" means: the thing used last. */
    val it: String? = null,
    /** The user has been working in this window. */
    val inUse: Boolean = false,
    private val seen: Observation? = null,
    val os: String = "",
) {
    /** Whether the file manager shows this folder already. */
    fun isAt(folder: String) = kind == Kind.FILES && seen != null && Names.squash(seen.title) == Names.squash(folder)
    fun inFiles() = Scene(Kind.FILES, offers, it, true, null, os)

    /** Whether something of this name can be seen right now. */
    fun shows(name: String) = seen != null && Grounding.find(Target(name, exact = true), seen.elements) is Grounding.Found.Sure

    enum class Kind { NONE, FILES, BROWSER, CALCULATOR, EDITOR, TERMINAL, OTHER }

    companion object {
        private val KNOWN = listOf(
            Kind.FILES to Regex("\\b(files|nautilus|dolphin|nemo|thunar|finder|explorer|pcmanfm)\\b"),
            Kind.CALCULATOR to Regex("calculator|\\bkcalc\\b"),
            Kind.TERMINAL to Regex("terminal|ptyxis|konsole|\\bconsole\\b|kitty|alacritty|ghostty|xterm"),
            Kind.EDITOR to Regex("text editor|text-editor|gedit|\\bkate\\b|notepad|mousepad|xed"),
            Kind.BROWSER to Regex("chrome|chromium|firefox|\\bbrave\\b|\\bedge\\b|\\bopera\\b|vivaldi|safari|web browser|epiphany"),
        )

        fun kind(seen: Observation?): Kind {
            if (seen == null || seen.blank) return Kind.NONE
            // The app says it best; a title can be about anything.
            for (text in listOf(seen.app, seen.title)) KNOWN.firstOrNull { it.second.containsMatchIn(text.lowercase()) }?.let { return it.first }
            return Kind.OTHER
        }
    }
}

/** What the words of a request came to without asking the model. */
sealed interface Reading {
    class Do(val plan: Plan) : Reading
    class Say(val text: String) : Reading

    /** Something is missing. [then] makes the full request from the answer. */
    class Ask(val question: String, val then: (String) -> String) : Reading
}

/**
 * The things people ask a computer for every day, each with the way that works every time. It reads
 * the user's own words, and also the lines of a plan the model wrote, so both end in the same steps.
 */
object Phrasebook {
    private const val VERBS = "open|launch|start|click|double[ -]?click|right[ -]?click|tap|press|hit|type|write|enter|scroll|take|close|quit|" +
        "search|look up|look for|google|go|navigate|visit|name|rename|call it|select|choose|pick|find|save|copy|cut|paste|undo|redo|play|pause|stop|show|tell|send|" +
        "create|make|add|run|switch|change|set|move|drag|delete|remove|trash|turn|enable|disable|toggle|mute|unmute|work out|calculate|compute|" +
        "minimi[sz]e|maximi[sz]e|refresh|reload|zoom|print|lock|check|tick|untick|uncheck|put|give|skip"

    // Only split where a new instruction starts, so "type salt and pepper" stays whole.
    private val BETWEEN = Regex(
        "\\s*(?:,\\s*(?:and\\s+)?(?:then\\s+|after that\\s+)?|\\s+and\\s+then\\s+|\\s+and\\s+(?:also\\s+)?|\\s+then\\s+|[.;]\\s+(?:then\\s+|and\\s+)?)(?=(?:please\\s+)?(?:$VERBS)\\b)",
        RegexOption.IGNORE_CASE
    )
    private val POLITE = Regex(
        "^(?:(?:please|now|then|okay|ok|hey|just|also|can you|could you|would you|will you|i want you to|i want to|i'd like you to|i'd like to|i need you to|go ahead and|let's|next)[, ]+)+",
        RegexOption.IGNORE_CASE
    )
    private val TRAILING = Regex("[, ]+(?:please|for me|now|right now|thanks|thank you)[.!?]*$", RegexOption.IGNORE_CASE)

    /** One instruction. [app] has to be in front for it, if it names one. */
    data class Clause(val text: String, val app: String? = null)

    /** The single instructions of a request, in order. */
    fun split(request: String): List<Clause> {
        var inApp: String? = null
        return clean(request).split(BETWEEN).map(::clean).filter { it.isNotEmpty() }.mapNotNull { t ->
            val end = t.trimEnd('.', '!', '?', ',', ' ')
            // "in the calculator, switch to …" has been cut in two.
            if (ONLY_HERE.matches(end)) return@mapNotNull null
            (ONLY_APP on end)?.let { inApp = it[1]; return@mapNotNull null }
            val before = inApp.also { inApp = null }
            (IN_APP on end)?.let { Clause(clean(it[2]), it[1]) }
                ?: (IN_APP_AFTER on end)?.takeIf { VERB.containsMatchIn(it[1]) }?.let { Clause(it[1], it[2]) }
                ?: Clause(t, before)
        }
    }

    private fun clean(s: String) = s.trim().replace(POLITE, "").replace(TRAILING, "").trim()

    private fun rx(pattern: String) = Regex(pattern, setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private infix fun Regex.on(text: String): List<String>? = matchEntire(text)?.groupValues

    private const val THE = "(?:the |my |a |an |this |that |your |its )?"
    private const val NAMED = "(?:called|named|with the name|titled)"
    private const val APPS = "files|file manager|nautilus|calculator|text editor|notepad|terminal|settings|chrome|google chrome|firefox|browser|web browser|brave|edge|safari|spotify|vs ?code|discord|slack|telegram"

    private val IN_APP = rx("(?:in|on|using|with|from) $THE($APPS)(?: app| window)?[, ]+(.+)")
    private val ONLY_APP = rx("(?:in|on|using|with|from) $THE($APPS)(?: app| window)?")
    private val ONLY_HERE = rx("(?:in|on) (?:this|here|that|it)(?: window| app| folder| page)?")
    private val IN_APP_AFTER = rx("(.+?) (?:in|on|using|with) $THE($APPS)(?: app| window)?")
    private val VERB = Regex("^(?:$VERBS)\\b", RegexOption.IGNORE_CASE)
    private val LAUNCH = Regex("^(?:launch|start|run) (?:up )?", RegexOption.IGNORE_CASE)
    private val HERE = rx("(?:in|on) (?:this|here|that|it)(?: window| app| folder| page)?[, ]+(.+)")
    private val HERE_AFTER = Regex(" (?:in here|here|in there|there|inside|in (?:this|that|it)(?: window| app| folder| page)?)$", RegexOption.IGNORE_CASE)

    /** Null when the words are not plain enough; the model has to help then. */
    fun read(text: String, scene: Scene): Reading? {
        var t = clean(text)
        typed(t)?.let { return it }
        t = t.trimEnd('.', '!', '?', ' ')
        (HERE on t)?.let { return read(it[1], scene) }
        if (Wording.onlyOpensAnApp(t)) t = t.replace(LAUNCH, "open ")
        return plain(t.replace(HERE_AFTER, ""), scene)
    }

    private fun kindOf(app: String) = Scene.kind(Observation(app = app))

    private fun plain(t: String, scene: Scene): Reading? =
        file(t, scene) ?: saving(t) ?: sum(t, scene) ?: sound(t, scene) ?: window(t, scene) ?: going(t, scene) ?: searching(t, scene) ?:
            keys(t) ?: switching(t, scene) ?: pointing(t, scene)

    // ── Building blocks ──────────────────────────────────────────────────────

    private fun act(plan: Plan) = Reading.Do(plan)
    private fun act(vararg steps: Step, say: String? = null, proof: Expect = Expect.Nothing, about: String? = null) = act(Plan(steps.toList(), say, proof, about))

    fun openApp(name: String) = Step(ToolCall.of(Tool.OPEN_APP, "name" to name), expect = Expect.Front(listOf(name)))
    private fun key(key: String, expect: Expect = Expect.Reaction, vararg orElse: Step) = Step(ToolCall.of(Tool.PRESS_KEY, "key" to key), null, expect, orElse.toList())
    private fun click(target: Target, kind: String = "", expect: Expect = if (target.opens) Expect.Elsewhere else Expect.Reaction, vararg orElse: Step) =
        Step(ToolCall.of(Tool.CLICK, "kind" to kind), target, expect, orElse.toList())
    private fun type(text: String, into: Target? = null) = Step(ToolCall.of(Tool.TYPE_TEXT, "text" to text), into, Expect.Shows(text))

    /** Presses the button that finishes a dialog. Enter does the same, but the computer asks before it submits text. */
    private fun finish(button: String, expect: Expect) = click(Target(button, exact = true), expect = expect, orElse = arrayOf(key("Enter", expect)))

    private fun unquote(s: String) = s.trim().trim('"', '“', '”', '‘', '’', '\'', '`').trim()

    // ── Typing ───────────────────────────────────────────────────────────────

    private val TYPE = rx("(?:type|write|enter|jot|note)(?: in| out| down)?:? (.+)")
    private val INTO = rx("(.+?) (?:in|into|on|to) (?:the |my )(.{2,40}?(?: field| box| bar| area| input)|search|title|name|subject|body|address bar|message)")

    private fun typed(t: String): Reading? {
        val what = (TYPE on t)?.get(1)?.trim() ?: return null
        if (t.startsWith("enter", true) && what.length < 2) return null
        val quoted = what.first() in "\"“'‘" && what.last() in "\"”'’"
        if (!quoted) (INTO on what)?.let { return act(type(unquote(it[1]), Target(it[2]))) }
        // "write an email to Sam" asks for content, which has to be made up first.
        if (!quoted && rx("(?:an?|the|some|my) .+").matches(what) && !t.startsWith("type", true)) return null
        return act(type(unquote(what)))
    }

    // ── Files ────────────────────────────────────────────────────────────────

    private val NEW_FOLDER = rx("(?:create|make|add|new)(?: me)? $THE(?:new |empty )?(?:folder|directory)(?: (?:here|in here|in this|in this folder))?(?:(?:,? and)? (?:$NAMED|name it|call it|for) (.+))?")
    private val NEW_FOLDER_2 = rx("(?:create|make|add)(?: me)? $THE(?:new )?(.{1,60}?) (?:folder|directory)")
    private val RENAME = rx("(?:rename|change the name of) $THE(?:file |folder )?(.+?) (?:to|as|into) (.+)")
    private val RENAME_2 = rx("(?:call|name) $THE(?:file |folder )?(.+?) (?:to |as )(.+)|give (.+?) the name (.+)")
    private val TRASH = rx("(?:delete|remove|trash|bin|throw away|get rid of) $THE(?:file |folder )?(.+?)(?: (?:file|folder))?")
    private val TRASH_2 = rx("(?:move|put|send|throw) $THE(?:file |folder )?(.+?)(?: file| folder)? (?:to|in|into) (?:the )?(?:trash|bin|recycle bin|rubbish)(?: bin)?")
    private val MOVE = rx("(move|copy) $THE(?:file |folder )?(.+?)(?: file| folder)? (?:to|into|in) $THE(.+?)(?: folder| directory)?")
    private val FIND_FILE = rx("(?:find|look for|locate|where is|where are|where's|search for) $THE(?:file |files |folder |document )?(?:$NAMED )?(.+?)(?: file| files| folder| document)?(?: (?:on|in) (?:my |the |this )?(?:computer|pc|files|laptop|home folder))?")
    private val A_FILE = Regex("(?i).+\\.[a-z0-9]{1,5}")

    private const val COMMON = "downloads|documents|pictures|photos|music|videos|desktop|home"
    private val IN_PLACE = rx("((?:rename|delete|remove|trash|create|make|add|open|show|bin|throw away|get rid of) .+?) (?:in|from|inside|into|on) $THE($COMMON)(?: folder| directory)?")
    private val HIDDEN = rx("(?:show|hide|display|toggle|view|see)(?: me)? (?:the |all |my )*hidden (?:files|folders|files and folders|items)")
    private val THE_TEXT = setOf("the text", "text", "the selection", "the selected text", "selected text", "selection", "what is selected")
    private val ALL_TEXT = setOf("everything", "all", "all text", "all the text", "all of it", "the whole text")

    private fun file(t: String, scene: Scene): Reading? {
        // "delete the report in my documents": go there, then do it.
        (IN_PLACE on t)?.let { m ->
            val folder = PLACES.getValue(m[2].lowercase())
            val inner = (file(m[1], scene.inFiles()) ?: going(m[1], scene.inFiles()))
            if (inner is Reading.Ask) return Reading.Ask(inner.question) { "${inner.then(it)} in my ${m[2]}" }
            val there = if (scene.isAt(folder.ifEmpty { "Home" })) emptyList() else (place(folder, scene) as Reading.Do).plan.steps.map(Step::needed)
            if (inner is Reading.Do) return act(Plan(there + inner.plan.steps, inner.plan.say, inner.plan.proof, about = inner.plan.about))
        }
        if (scene.kind == Scene.Kind.FILES && HIDDEN.matches(t)) return act(key("ctrl+h"), say = "Toggled the hidden files")
        if (scene.kind != Scene.Kind.FILES && scene.inUse) (TRASH on t)?.get(1)?.trim()?.lowercase()?.let { what ->
            if (what in ALL_TEXT) return act(key("ctrl+a", Expect.Nothing), key("Delete"), say = "Deleted everything in it")
            if (what in IT + THE_TEXT) return act(key("Delete"), say = "Deleted it")
        }
        ((NEW_FOLDER on t)?.get(1) ?: (NEW_FOLDER_2 on t)?.get(1)?.takeIf { it.lowercase() !in setOf("new", "empty") })?.let { name ->
            return if (name.isBlank()) Reading.Ask("What should the folder be called?") { "create a new folder named ${unquote(it)}" } else newFolder(unquote(name), scene)
        }
        ((RENAME on t)?.let { it[1] to it[2] } ?: (RENAME_2 on t)?.let { (it[1] + it[3]) to (it[2] + it[4]) })?.let { (old, new) ->
            val from = refersTo(old, scene) ?: return Reading.Ask("Which one should I rename?") { "rename ${unquote(it)} to $new" }
            return rename(from, unquote(new), scene)
        }
        ((TRASH_2 on t) ?: (TRASH on t))?.let { m ->
            // Only things in a file manager: "delete the last word" is something else.
            if (scene.kind != Scene.Kind.FILES && !A_FILE.matches(unquote(m[1])) && TRASH_2.matchEntire(t) == null) return null
            val what = refersTo(m[1], scene) ?: return Reading.Ask("Which one should I move to the trash?") { "move ${unquote(it)} to the trash" }
            return trash(what, scene)
        }
        (MOVE on t)?.let { m ->
            if (scene.kind != Scene.Kind.FILES) return null
            val what = refersTo(m[2], scene) ?: return null
            val copy = m[1].equals("copy", true)
            val there = PLACES[m[3].lowercase()]?.let { (place(it, scene) as Reading.Do).plan.steps } ?: listOf(openItem(m[3]))
            return act(
                Plan(
                    listOf(select(what), key(if (copy) "ctrl+c" else "ctrl+x", Expect.Nothing)) + there.map(Step::needed) + key("ctrl+v", Expect.Shows(what)),
                    "${if (copy) "Copied" else "Moved"} $what to ${m[3]}", Expect.Shows(what), about = what
                )
            )
        }
        (FIND_FILE on t)?.let { m ->
            val where = t.contains(Regex("\\b(computer|pc|laptop|home folder)\\b", RegexOption.IGNORE_CASE))
            val what = unquote(m[1])
            val asksForOne = t.startsWith("where", true) || t.contains(Regex("\\b(file|files|folder|document)\\b", RegexOption.IGNORE_CASE)) || A_FILE.matches(what)
            if ((where || asksForOne) && Tool.FIND_FILES.id in scene.offers) return act(Step(ToolCall.of(Tool.FIND_FILES, "name" to what), expect = Expect.Nothing), about = what)
        }
        return null
    }

    private fun inFiles(scene: Scene) = if (scene.kind == Scene.Kind.FILES) emptyList() else listOf(openApp("Files"))
    private fun select(name: String) = Step(ToolCall.of(Tool.CLICK), Target(name, exact = true), Expect.Selected(name), must = true)

    fun newFolder(name: String, scene: Scene) = act(
        Plan(
            inFiles(scene) + listOf(key("ctrl+shift+n", Expect.Field), type(name), finish("Create", Expect.Shows(name))),
            "Created the folder $name", Expect.Shows(name), name
        )
    )

    fun rename(old: String, new: String, scene: Scene): Reading {
        // Without an ending the file keeps the one it has: only the name in front of it is selected.
        val whole = '.' in new || '.' !in old
        val full = if (whole) new else new + "." + old.substringAfterLast('.')
        return act(
            Plan(
                inFiles(scene) + listOfNotNull(
                    select(old), key("F2", Expect.Field), if (whole) key("ctrl+a", Expect.Nothing) else null, type(new), finish("Rename", Expect.Gone(old))
                ),
                "Renamed $old to $full", Expect.Shows(new), full
            )
        )
    }

    fun trash(name: String, scene: Scene) =
        act(Plan(inFiles(scene) + listOf(select(name), key("Delete", Expect.Gone(name))), "Moved $name to the trash", Expect.Gone(name)))

    private val IT = setOf("it", "this", "that", "them", "this one", "that one", "the file", "the folder", "file", "folder", "this file", "this folder", "that file", "that folder", "the same")

    /** The name meant by [words], which may be "it". Null when that is not known. */
    private fun refersTo(words: String, scene: Scene): String? = unquote(words).let { if (it.lowercase() in IT) scene.it else it }

    // ── Saving ───────────────────────────────────────────────────────────────

    private val SAVE_AS = rx("save(?: (?:it|this|that|the file|the document|this file|this document|the page))? (?:as|under|with the name|$NAMED) (.+)")
    private val SAVE = rx("save(?: (?:it|this|that|the file|the document|this file|this document|my work|the changes|changes))?")

    private fun saving(t: String): Reading? {
        (SAVE_AS on t)?.let { return saveAs(unquote(it[1])) }
        if (SAVE.matches(t)) return act(key("ctrl+s", Expect.Nothing), say = "Pressed save")
        return null
    }

    fun saveAs(name: String) = act(
        key("ctrl+shift+s", Expect.Field, key("ctrl+s", Expect.Field)), key("ctrl+a", Expect.Nothing), type(name),
        Step(ToolCall.of(Tool.CLICK), Target("Save", exact = true), Expect.Taken(name), unless = "Replace" to "There is already a file called $name. Say “click Replace” to overwrite it."),
        say = "Saved it as $name", proof = Expect.Shows(name.substringBeforeLast('.')), about = name
    )

    // ── Sums ─────────────────────────────────────────────────────────────────

    private val SUM = rx("(?:work out|calculate|compute|figure out|solve|what is|what's|whats|how much is|do)?(?: the (?:sum|product|result|answer) of)? ?(.*\\d.*)")

    private fun sum(t: String, scene: Scene): Reading? {
        val sum = (SUM on t)?.get(1)?.let(Sums::read) ?: return null
        if (scene.kind != Scene.Kind.CALCULATOR) return Reading.Say("That's ${sum.result}.")
        return act(
            key("Escape", Expect.Nothing), type(sum.typed), finish("=", Expect.Shows(sum.result)),
            say = "That's ${sum.result}", proof = Expect.Shows(sum.result)
        )
    }

    // ── Sound and players ────────────────────────────────────────────────────

    private val VOLUME_TO = rx("(?:set|turn|change|put) (?:the |my )?(?:volume|sound)(?: up| down)? (?:to|at) (\\d{1,3}) ?(?:%|percent)?")
    private val LOUDER = rx("(?:turn|put) (?:the |my )?(?:volume|sound|music|it) (up|down)|(?:turn) (up|down) (?:the |my )?(?:volume|sound|music)|(louder|quieter)|(?:make it|volume) (louder|quieter|up|down)|(increase|raise|lower|decrease|reduce) (?:the |my )?(?:volume|sound)")
    private val PLAY_PAUSE = rx("(?:play|pause|resume|stop)(?: (?:the |my |this )?(?:music|song|video|playback|track|player|it))?")
    private val SKIP = rx("(?:play |skip to |go to )?(?:the )?(next|previous|last) (?:song|track|video)|(skip)(?: (?:this|the)? ?(?:song|track))?")

    private fun sound(t: String, scene: Scene): Reading? {
        fun volume(vararg how: Pair<String, String>) = act(Step(ToolCall.of(Tool.VOLUME, *how), expect = Expect.Nothing)).takeIf { Tool.VOLUME.id in scene.offers }
        fun media(action: String) = act(Step(ToolCall.of(Tool.MEDIA, "action" to action), expect = Expect.Nothing)).takeIf { Tool.MEDIA.id in scene.offers }
        (VOLUME_TO on t)?.let { return volume("level" to it[1].toInt().coerceIn(0, 100).toString()) }
        (LOUDER on t)?.let { m ->
            val how = m.drop(1).first { it.isNotEmpty() }.lowercase()
            return volume("change" to if (how in setOf("up", "louder", "increase", "raise")) "up" else "down")
        }
        if (rx("mute(?: (?:the |my )?(?:sound|volume|computer|it))?").matches(t)) return volume("level" to "0")
        if (PLAY_PAUSE.matches(t)) return media("play_pause")
        (SKIP on t)?.let { return media(if (it[1].lowercase() in setOf("previous", "last")) "previous" else "next") }
        return null
    }

    // ── Windows ──────────────────────────────────────────────────────────────

    private val CLOSE = rx("(?:close|quit|exit)(?: (?:the |this |that |my )?(.+?)?)?(?: (?:window|app|application|program))?")
    private val SHORTCUTS = listOf(
        rx("(?:open |create |make |add )?(?:a |another )?new tab") to "ctrl+t", rx("(?:open )?(?:a |another )?new window") to "ctrl+n",
        rx("close (?:the |this |that |current )*tab") to "ctrl+w", rx("(?:reopen|open) (?:the )?(?:last )?closed tab") to "ctrl+shift+t",
        rx("(?:go to |switch to |show )?(?:the )?next tab") to "ctrl+PageDown", rx("(?:go to |switch to |show )?(?:the )?previous tab") to "ctrl+PageUp",
        rx("(?:refresh|reload)(?: (?:the |this )?(?:page|tab|site|website|window))?") to "F5",
        rx("(?:go )?back(?: a page| to the (?:previous|last) (?:page|folder))?|(?:go|get back) to the (?:previous|last) (?:page|folder)") to "alt+Left",
        rx("go forward(?: a page)?") to "alt+Right", rx("(?:go )?up a (?:folder|level)|go to the parent folder") to "alt+Up",
        rx("minimi[sz]e(?: (?:the |this |that )?(?:window|app|it))?") to "super+h", rx("maximi[sz]e(?: (?:the |this |that )?(?:window|app|it))?|make (?:the |this )?window bigger") to "super+Up",
        rx("(?:switch|change|go to)(?: to)? (?:the )?(?:next|other|previous|last) (?:window|app)|switch windows?") to "alt+Tab",
        rx("(?:show|go to) (?:the |my )?desktop") to "super+d", rx("(?:make it |go |switch to |enter |exit |leave )?(?:to )?full ?screen(?: mode)?") to "F11",
        rx("lock (?:the |my |this )?(?:screen|computer|pc|laptop)") to "super+l", rx("print(?: (?:it|this|the page|the document|this page))?") to "ctrl+p",
        rx("select (?:all|everything)(?: the)?(?: text| files)?") to "ctrl+a", rx("copy(?: (?:it|this|that|the text|the selection))?") to "ctrl+c",
        rx("cut(?: (?:it|this|that))?") to "ctrl+x", rx("paste(?: (?:it|this|that|the text))?") to "ctrl+v",
        rx("undo(?: (?:it|this|that|the last change))?") to "ctrl+z", rx("redo(?: (?:it|this|that))?") to "ctrl+shift+z",
        rx("zoom in|make (?:the )?text (?:bigger|larger)") to "ctrl+plus", rx("zoom out|make (?:the )?text smaller") to "ctrl+minus",
        rx("(?:scroll|go|jump) to (?:the )?(?:very )?(?:top|start|beginning)(?: of the page)?") to "ctrl+Home", rx("(?:scroll|go|jump) to (?:the )?(?:very )?(?:bottom|end)(?: of the page)?") to "ctrl+End",
    )
    private val UNSEEN = setOf("ctrl+c", "super+l", "ctrl+Home", "ctrl+End", "ctrl+z", "ctrl+shift+z", "ctrl+a", "super+Up", "F11", "ctrl+plus", "ctrl+minus", "F5")

    private fun window(t: String, scene: Scene): Reading? {
        SHORTCUTS.firstOrNull { it.first.matches(t) }?.second?.let { k ->
            // Some do their work without anything on the list of elements changing.
            return act(key(k, if (k in UNSEEN) Expect.Nothing else Expect.Reaction))
        }
        (CLOSE on t)?.let { m ->
            val what = m[1].trim()
            val close = key("alt+F4", Expect.Left)
            if (what.isEmpty() || what.lowercase() in IT + setOf("window", "app", "application", "current window")) return act(close, say = "Closed the window")
            if (rx(".*(?:dialog|popup|pop-up|menu|message)").matches(what)) return act(key("Escape"), say = "Closed it")
            if (rx(".*\\btabs?").matches(what)) return null
            return if (kindOf(what) == scene.kind && scene.kind != Scene.Kind.OTHER) act(close, say = "Closed $what") else act(openApp(what), close, say = "Closed $what")
        }
        return null
    }

    // ── Going somewhere ──────────────────────────────────────────────────────

    /** Folders everybody has, by what people call them. */
    private val PLACES = mapOf(
        "downloads" to "Downloads", "download" to "Downloads", "documents" to "Documents", "document" to "Documents", "pictures" to "Pictures", "photos" to "Pictures",
        "music" to "Music", "videos" to "Videos", "desktop" to "Desktop", "home" to "", "templates" to "Templates", "public" to "Public",
    )
    private val SITES = mapOf(
        "youtube" to "https://www.youtube.com", "google" to "https://www.google.com", "gmail" to "https://mail.google.com", "github" to "https://github.com",
        "wikipedia" to "https://www.wikipedia.org", "reddit" to "https://www.reddit.com", "whatsapp web" to "https://web.whatsapp.com", "google maps" to "https://maps.google.com",
        "maps" to "https://maps.google.com", "netflix" to "https://www.netflix.com", "amazon" to "https://www.amazon.com", "twitter" to "https://x.com", "instagram" to "https://www.instagram.com",
        "facebook" to "https://www.facebook.com", "linkedin" to "https://www.linkedin.com", "chatgpt" to "https://chatgpt.com", "google drive" to "https://drive.google.com",
        "google docs" to "https://docs.google.com", "google calendar" to "https://calendar.google.com", "stack overflow" to "https://stackoverflow.com",
    )
    private val GO = rx("(?:open|go to|go into|navigate to|visit|show me|show|bring up|pull up|take me to|browse to|get to|get into) (?:up )?(.+)")
    private val FOLDER = rx("$THE(.+?)(?:'s)? (?:folder|directory)")
    private val ADDRESS = rx("(?:https?://)?((?:[a-z0-9-]+\\.)+[a-z]{2,}(?:/\\S*)?)")
    private val SITE = rx("(?:the )?(.+?)(?: website| site|\\.com)?")
    private val MENU = rx("$THE(.{1,30}?) ?menu(?: (?:in|of) (?:the |my )?(.{2,40}?)(?: app| window)?)?")

    private fun going(t: String, scene: Scene): Reading? {
        val where = (GO on t)?.get(1)?.trim() ?: return null
        val name = unquote(where.replace(rx("^$THE(.+)$"), "$1"))
        (MENU on where)?.let { m ->
            val click = click(Target("${m[1]} menu".trim(), where = "menu"))
            return if (m[2].isBlank()) act(click) else act(openApp(m[2]), click)
        }
        if (name.lowercase() in setOf("trash", "the trash", "bin", "recycle bin")) return act(Plan(inFiles(scene) + click(Target("Trash"), expect = Expect.Elsewhere), "Opened the trash"))
        // Something ending like a file is one, unless its ending is that of a site.
        (ADDRESS on name)?.let { m -> if (m[1].substringBefore('/').substringAfterLast('.').lowercase() !in ENDINGS) return website("https://${m[1]}", scene) }
        val folder = (FOLDER on where)?.get(1)
        PLACES[(folder ?: name).lowercase()]?.takeIf { folder != null || scene.kind == Scene.Kind.FILES || !t.startsWith("open", true) || (folder ?: name).lowercase() in setOf("downloads", "documents", "pictures", "videos", "desktop") }
            ?.let { return place(it, scene) }
        if (folder != null) return refersTo(folder, scene)?.let { item(it, scene) }
        if (A_FILE.matches(name) || name.lowercase() in IT) return refersTo(name, scene)?.let { item(it, scene) }
        if (scene.shows(name) && name.lowercase() !in KNOWN_APPS) {
            return if (scene.kind == Scene.Kind.FILES) item(name, scene) else if (scene.inUse) act(click(Target(name)), about = name) else null
        }
        SITES[(SITE on name)!![1].lowercase()]?.takeIf { !t.startsWith("open", true) || scene.kind == Scene.Kind.BROWSER || name.contains(rx("(?:website|site|\\.com)$")) }?.let { return website(it, scene) }
        // "go to Sound" in Settings means a page of it, "open Sound" may as well be an app.
        val inWindow = scene.inUse && !t.startsWith("open", true)
        if (inWindow || !Wording.onlyOpensAnApp(t)) return if (name.split(' ').size > 5 || !scene.inUse) null else act(click(Target(name, explore = true)), about = name)
        val app = openApp(Wording.appName(t))
        // "open YouTube" means the site unless there is an app for it.
        val site = SITES[Wording.appName(t).lowercase()]?.let { (website(it, scene) as? Reading.Do)?.plan?.steps?.singleOrNull() }
        return act(Step(app.call, null, app.expect, listOfNotNull(site)))
    }

    private val ENDINGS = setOf("txt", "pdf", "md", "csv", "doc", "docx", "odt", "xls", "xlsx", "ods", "ppt", "pptx", "png", "jpg", "jpeg", "gif", "webp", "svg", "mp3", "mp4", "mkv", "wav", "zip", "tar", "gz", "json", "xml", "html", "py", "js", "ts", "rs", "kt", "java", "sh", "log")
    private val KNOWN_APPS = APPS.split('|').toSet()

    /** The address of a site people know by name. */
    fun site(name: String): String? = SITES[name.trim().lowercase()]

    /** A web address: by the computer itself when it can, else through the browser's address bar. */
    fun website(address: String, scene: Scene): Reading {
        val shown = address.removePrefix("https://").removePrefix("www.").substringBefore('?')
        if (Tool.OPEN.id in scene.offers) return act(Step(ToolCall.of(Tool.OPEN, "target" to address)), say = "Opened $shown")
        return act(
            Plan(
                (if (scene.kind == Scene.Kind.BROWSER) emptyList() else listOf(openApp("web browser"))) +
                    listOf(key("ctrl+l", Expect.Nothing), type(address.removePrefix("https://")), key("Enter", Expect.Elsewhere)), "Opened $shown"
            )
        )
    }

    private fun place(folder: String, scene: Scene): Reading {
        val shown = folder.ifEmpty { "Home" }
        // From wherever the file manager is, the home folder is one key away.
        val clicking = if (folder.isEmpty()) listOf(key("alt+Home", Expect.Front(listOf("Home"))))
        else listOf(openItem(folder, orElse = arrayOf(key("alt+Home", Expect.Nothing), openItem(folder))))
        val open = Step(ToolCall.of(Tool.OPEN, "target" to "~/$folder"), expect = Expect.Front(listOf(shown)), orElse = emptyList())
        // A second window only when the folder isn't in sight.
        if (Tool.OPEN.id in scene.offers && scene.kind == Scene.Kind.FILES && folder.isNotEmpty() && scene.shows(folder)) return act(openItem(folder, orElse = arrayOf(open)), say = "Opened $shown", about = shown)
        if (Tool.OPEN.id in scene.offers) return act(open, say = "Opened $shown", about = shown)
        return act(Plan(inFiles(scene) + clicking, "Opened $shown", about = shown))
    }

    private fun openItem(name: String, vararg orElse: Step) = click(Target(name, opens = true), orElse = orElse)

    private fun item(name: String, scene: Scene): Reading? = when {
        scene.kind != Scene.Kind.NONE && (scene.kind == Scene.Kind.FILES || scene.inUse) -> act(openItem(name), say = "Opened $name", about = name)
        else -> act(openApp("Files"), openItem(name), say = "Opened $name", about = name)
    }

    // ── Questions about files ────────────────────────────────────────────────

    private val HOW_MANY = rx("how many (files|folders|things|items|pictures|photos|documents|videos|songs)(?: are| do i have| have i got)?(?: there)? (?:in|on|inside) $THE($COMMON)(?: folder| directory)?")
    private val WHICH_FILE = rx("(?:what|which|show me|tell me)(?:'s| is| are)? ?(?:the |my )?(?:name of the )?(biggest|largest|smallest|newest|latest|most recent|oldest)? ?(?:file|document|thing|item)?(?: is)? ?(?:in|on|inside) $THE($COMMON)(?: folder| directory)?(?: is(?: the)? (biggest|largest|smallest|newest|latest|most recent|oldest)(?: file| one)?)?")

    /** Commands that only read, written here so that they are right every time. */
    fun about(question: String, scene: Scene): Reading? {
        if (scene.os.startsWith("win", true)) return null
        val t = clean(question).trimEnd('.', '!', '?', ' ')
        fun ask(command: String, tell: (String) -> String) =
            act(Plan(listOf(Step(ToolCall.of(Tool.RUN_COMMAND, "command" to command), expect = Expect.Nothing)), tell = tell))
        fun path(place: String) = PLACES.getValue(place.lowercase()).let { if (it.isEmpty()) "~" else "~/$it" }
        (HOW_MANY on t)?.let { m ->
            val folders = m[1].startsWith("folder", true)
            val only = when { folders -> " | grep /$"; m[1].lowercase() in setOf("things", "items") -> ""; else -> " | grep -v /" }
            return ask("ls -p ${path(m[2])}$only | wc -l") { out ->
                val n = out.trim().lines().last().trim()
                val kind = m[1].lowercase()
                if (n == "1") "There is 1 ${kind.removeSuffix("s")} in ${m[2]}." else "There are $n $kind in ${m[2]}."
            }
        }
        (WHICH_FILE on t)?.let { m ->
            val how = (m[1] + m[3]).lowercase()
            val sort = when (how) { "" -> return null; "biggest", "largest" -> "S"; "smallest" -> "Sr"; "oldest" -> "tr"; else -> "t" }
            return ask("ls -p$sort ${path(m[2])} | grep -v / | head -1") { out ->
                out.trim().lines().last().ifBlank { null }?.let { "The $how file in ${m[2]} is $it." } ?: "There are no files in ${m[2]}."
            }
        }
        return null
    }

    // ── Searching ────────────────────────────────────────────────────────────

    private val SEARCH = rx("(?:search|look up|look for|find|google)(?: (?:for|up))? (.+)")
    private val WEB = rx("(.+?) (?:on|in|with) (?:the )?(?:web|internet|google|net|online)|(?:the )?(?:web|internet|google) for (.+)")
    private val ON_SITE = rx("(.+?) (?:on|in) (youtube|wikipedia|amazon|github|reddit|google maps|maps|spotify)|(youtube|wikipedia|amazon|github|reddit) for (.+)")
    private val PLAY_ON = rx("play (?:some |the |a )?(.+?) (?:on|from) youtube")
    private val SITE_SEARCH = mapOf(
        "youtube" to "https://www.youtube.com/results?search_query=", "wikipedia" to "https://en.wikipedia.org/w/index.php?search=", "amazon" to "https://www.amazon.com/s?k=",
        "github" to "https://github.com/search?q=", "reddit" to "https://www.reddit.com/search/?q=", "google maps" to "https://www.google.com/maps/search/", "maps" to "https://www.google.com/maps/search/",
    )

    private fun searching(t: String, scene: Scene): Reading? {
        (PLAY_ON on t)?.let { return webSearch(it[1], "youtube", scene) }
        val what = unquote((SEARCH on t)?.get(1) ?: return null)
        (ON_SITE on what)?.let { m ->
            val site = (m[2] + m[3]).lowercase()
            return if (site in SITE_SEARCH) webSearch(m[1] + m[4], site, scene) else act(openApp(site), *searchHere(m[1]).toTypedArray(), say = "Searched for ${m[1]}")
        }
        (WEB on what)?.let { return webSearch(it[1] + it[2], null, scene) }
        return search(what, scene, onTheWeb = rx("(?:google|look up) .+").matches(t))
    }

    fun search(what: String, scene: Scene, onTheWeb: Boolean = false): Reading =
        if (onTheWeb || scene.kind == Scene.Kind.BROWSER || scene.kind == Scene.Kind.NONE || !scene.inUse && scene.kind != Scene.Kind.FILES) webSearch(what, null, scene)
        else act(Plan(searchHere(what), "Searched for $what", Expect.Shows(what)))

    /** The search of the app in front. Most show results while typing; Enter would open the first one. */
    private fun searchHere(what: String) = listOf(key("ctrl+f", Expect.Field, click(Target("Search"), expect = Expect.Field)), type(what))

    private fun webSearch(what: String, site: String?, scene: Scene): Reading {
        val words = java.net.URLEncoder.encode(what.trim(), "UTF-8")
        val opened = website((site?.let { SITE_SEARCH.getValue(it) } ?: "https://www.google.com/search?q=") + words, scene) as Reading.Do
        return act(Plan(opened.plan.steps, "Searched ${site?.replaceFirstChar(Char::uppercase) ?: "the web"} for ${what.trim()}", about = what.trim()))
    }

    // ── Keys, scrolling, a picture ───────────────────────────────────────────

    private val PRESS = rx("(?:press|hit|push|use)(?: the)? (.{1,40}?)(?: (\\d{1,2}|two|three|four|five) times)?")
    private val SCROLL = rx("scroll(?: (?:the page|the window|it))? ?(up|down)?(?: (a bit|a little|a lot|more|further|the page|the window|a page))?")

    private fun keys(t: String): Reading? {
        if (Wording.onlyWantsScreenshot(t)) return act(Step(ToolCall.of(Tool.LOOK), expect = Expect.Nothing), say = "Here's your screen")
        (SCROLL on t)?.let { m ->
            val amount = when (m[2].lowercase()) { "a bit", "a little" -> "3"; "a lot", "a page" -> "12"; else -> "" }
            // At its end a page doesn't move any more, which is no failure.
            return act(Step(ToolCall.of(Tool.SCROLL, "direction" to m[1].lowercase().ifEmpty { "down" }, "amount" to amount), expect = Expect.Nothing))
        }
        (PRESS on t)?.let { m ->
            val k = keyNamed(m[1]) ?: return null
            val times = m[2].toIntOrNull() ?: listOf("", "", "two", "three", "four", "five").indexOf(m[2].lowercase()).coerceAtLeast(1)
            // Enter always does something; many other keys do their work unseen.
            return act(*Array(times.coerceIn(1, 20)) { key(k, if (k == "Enter" && times == 1) Expect.Reaction else Expect.Nothing) })
        }
        return null
    }

    private val NAMED_KEYS = mapOf(
        "enter" to "Enter", "return" to "Enter", "escape" to "Escape", "esc" to "Escape", "tab" to "Tab", "space" to "space", "space bar" to "space", "spacebar" to "space",
        "backspace" to "BackSpace", "delete" to "Delete", "del" to "Delete", "home" to "Home", "end" to "End", "up" to "Up", "down" to "Down",
        "left" to "Left", "right" to "Right", "page up" to "PageUp", "page down" to "PageDown", "pageup" to "PageUp", "pagedown" to "PageDown",
    )
    private val MODIFIERS = mapOf("ctrl" to "ctrl", "control" to "ctrl", "alt" to "alt", "shift" to "shift", "super" to "super", "windows" to "super", "win" to "super", "cmd" to "super", "command" to "super")

    /** "ctrl+shift+t" from what somebody says, or null when that isn't a key. */
    fun keyNamed(spoken: String): String? {
        val s = spoken.trim().lowercase().replace(Regex("\\s+(key|arrow|button)$"), "").replace(Regex("^arrow "), "")
        NAMED_KEYS[s]?.let { return it }
        if (s.matches(Regex("f([1-9]|1[0-2])"))) return s.uppercase()
        val parts = s.split(Regex("\\s*[+-]\\s*|\\s+(?:and\\s+|plus\\s+)?")).filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        val modifiers = parts.dropLast(1).map { MODIFIERS[it] ?: return null }
        val last = parts.last()
        val final = NAMED_KEYS[last] ?: last.takeIf { it.length == 1 } ?: last.uppercase().takeIf { it.matches(Regex("F([1-9]|1[0-2])")) } ?: return null
        return (modifiers + final).joinToString("+")
    }

    // ── Switches and choices ─────────────────────────────────────────────────

    private val ON_OFF = rx("(?:turn|switch) (on|off) $THE(.+)|(?:turn|switch) $THE(.+?) (on|off)")
    private val ENABLE = rx("(enable|activate|check|tick|disable|deactivate|uncheck|untick) $THE(.+)")
    private val CHOOSE = rx("(?:switch|change|set|put)(?: (?:it|this|that|the .{2,30}?|to))*? (?:to|into|in) $THE(.+)|(?:select|choose|pick|switch to|change to) $THE(.+)")

    private fun switching(t: String, scene: Scene): Reading? {
        ((ON_OFF on t)?.let { (it[2] + it[3]) to (it[1] + it[4]).lowercase() }
            ?: (ENABLE on t)?.let { it[2] to if (it[1].lowercase() in setOf("enable", "activate", "check", "tick")) "on" else "off" })?.let { (what, state) ->
            if (what.split(' ').size > 6 || scene.kind == Scene.Kind.NONE && !scene.inUse) return null
            return act(click(Target(what, explore = true, state = state)), say = "Turned $state $what", about = what)
        }
        (CHOOSE on t)?.let { m ->
            val what = unquote(m[1] + m[2])
            if (what.split(' ').size > 5 || scene.kind == Scene.Kind.NONE && !scene.inUse || what.lowercase() in IT) return null
            return act(click(Target(what, explore = true)), say = "Switched to $what".takeIf { m[1].isNotEmpty() }, about = what)
        }
        return null
    }

    // ── Pointing at something ────────────────────────────────────────────────

    private val POINT = rx("(click|tap|hit|press|double[ -]?click|right[ -]?click)(?: on)?(?: the)? (.{1,80})")
    private val PLACE = rx("(.+?)(?: icon)? (?:at|on|in|to) (?:the )?((?:top|bottom|upper|lower|middle|center)?[ -]?(?:left|right|top|bottom|center)(?: corner| side)?)")

    private fun pointing(t: String, scene: Scene): Reading? {
        val m = (POINT on t) ?: return null
        val verb = m[1].lowercase().replace(Regex("[ -]"), "")
        val (words, side) = (PLACE on m[2].trim())?.let { it[1] to it[2] } ?: (m[2].trim() to "")
        val what = refersTo(words, scene) ?: return null
        val kind = when (verb) { "doubleclick" -> "double"; "rightclick" -> "right"; else -> "" }
        return act(click(Target(what, side), kind), about = Names.shown(what))
    }

    // ── The model's plans ────────────────────────────────────────────────────

    private val LINE = Regex("(?:\\d+[.)] *|[-*] *)?(OPEN|CLICK|TYPE|PRESS|NEW FOLDER|RENAME|TRASH|GO TO|SEARCH|SAVE AS|SCROLL|RUN)\\b[: ]*(.*)")

    /** The steps a line of a plan stands for; null when it isn't one of the known forms. */
    fun line(line: String, scene: Scene): Pair<String, Plan>? {
        val m = LINE.matchEntire(line.trim().trim('`', '"')) ?: return null
        val what = unquote(m.groupValues[2].trimEnd('.'))
        val order = m.groupValues[1]
        if (what.isEmpty() && order != "SCROLL") return null
        val reading: Reading? = when (order) {
            "OPEN" -> act(openApp(what))
            "CLICK" -> act(click(Target(what, explore = true)), about = what)
            "TYPE" -> act(type(what))
            "PRESS" -> keyNamed(what)?.let { act(key(it, Expect.Nothing)) } ?: act(click(Target(what)))
            "NEW FOLDER" -> newFolder(what, scene)
            "RENAME" -> what.split(Regex(" *> *| +to +")).takeIf { it.size == 2 }?.let { rename(unquote(it[0]), unquote(it[1]), scene) }
            "TRASH" -> trash(what, scene)
            "GO TO" -> going("go to $what", scene)
            "SEARCH" -> search(what, scene)
            "SAVE AS" -> saveAs(what)
            "SCROLL" -> keys("scroll ${what.lowercase().takeIf { it == "up" } ?: "down"}")
            "RUN" -> act(Step(ToolCall.of(Tool.RUN_COMMAND, "command" to what), expect = Expect.Nothing))
            else -> null
        }
        return (reading as? Reading.Do)?.let { "$order $what" to it.plan }
    }
}
