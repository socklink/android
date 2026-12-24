package sols.sync.agent.core

/** What the screen has to show after a step. This is how the agent knows that something worked. */
sealed interface Expect {
    /** Can't be seen, or doesn't matter. */
    data object Nothing : Expect

    /** Anything at all is different. */
    data object Reaction : Expect

    /** A field is ready for text. */
    data object Field : Expect

    /** Another page, folder or window. */
    data object Elsewhere : Expect

    /** The window that was in front is gone. */
    data object Left : Expect

    /** The window in front belongs to one of these. */
    data class Front(val names: List<String>) : Expect
    data class Shows(val text: String) : Expect
    data class Gone(val text: String) : Expect

    /** This item, and no other one like it, is selected. */
    data class Selected(val name: String) : Expect

    /** The field with this text is gone, so the dialog took it. */
    data class Taken(val text: String) : Expect

    /** Null when it can't be told. */
    fun met(before: Observation?, now: Observation): Boolean? = when (this) {
        Nothing -> true
        Reaction -> now.differsFrom(before)
        // Not every field says that it has the focus, but one that has just come up has it.
        Field -> if (now.elements.isEmpty()) now.differsFrom(before) else now.focus != null || now.newField(before)
        // No window at all: it may still come, or be one that doesn't describe itself.
        Elsewhere -> if (now.blank) null else now.isElsewhereThan(before)
        Left -> now.blank || before != null && (now.app != before.app || now.title != before.title)
        is Front -> if (now.blank) null else names.any { inFront(it, now) }
        is Shows -> shows(text, now)
        is Gone -> gone(text, before, now)
        is Selected -> selected(name, now)
        is Taken -> Left.met(before, now) == true || now.elements.none { it.editable && Wording.normalize(text) in Wording.normalize(it.value) }
    }

    companion object {
        fun inFront(name: String, now: Observation): Boolean {
            val wanted = Names.squash(name)
            val app = Names.squash(now.app)
            val title = Names.squash(now.title)
            return wanted.isNotEmpty() && (wanted in app || wanted in title || app.length > 3 && app in wanted) ||
                Names.fit(name, now.app) >= 0.75
        }

        private fun gone(text: String, before: Observation?, now: Observation): Boolean? {
            if (now.elements.isEmpty()) return null
            fun Observation.having() = elements.filter { !it.editable && Names.fit(text, it.name) >= 0.86 }
            // "photo.txt was moved to the trash" is only a message about it.
            val onlyText = before?.having().orEmpty().let { it.isNotEmpty() && it.all(Element::passive) }
            return now.having().none { onlyText || !it.passive }
        }

        /** Whether there are more fields than in [before]. */
        fun Observation.newField(before: Observation?) =
            before != null && before.elements.isNotEmpty() && elements.count { it.editable && it.enabled } > before.elements.count { it.editable && it.enabled }

        private fun selected(name: String, now: Observation): Boolean? {
            if (now.elements.isEmpty()) return null
            fun Element.on() = value == "selected"
            val item = now.elements.firstOrNull { it.on() && Names.fit(name, it.name) >= 0.86 } ?: return false
            return now.elements.none { it.on() && it.role == item.role && it.id != item.id }
        }

        private fun shows(text: String, now: Observation): Boolean? {
            val wanted = Wording.normalize(text).take(60)
            if (wanted.isEmpty()) return null
            if (wanted in Wording.normalize(now.title)) return true
            if (now.elements.isEmpty()) return if (wanted in Wording.normalize(now.text(text, 4000))) true else null
            return now.elements.any { wanted in Wording.normalize(it.value) || wanted in Wording.normalize(it.name) }
        }
    }
}

/** One step of a plan: what to do, on what, and how to tell that it worked. */
class Step(
    val call: ToolCall,
    /** What has to be found on the screen first. */
    val target: Target? = null,
    val expect: Expect = Expect.Reaction,
    /** Another way to the same end, all of it in order, for when this one doesn't work. */
    val orElse: List<Step> = emptyList(),
    /** Going on without having seen [expect] could do harm. */
    val must: Boolean = false,
    /** A button that means trouble, and what to say when it is there. */
    val unless: Pair<String, String>? = null,
) {
    /** The same step, but nothing after it happens unless it is seen to work. */
    fun needed() = Step(call, target, expect, orElse, true, unless)
}

/** Steps that carry out one part of a request. */
class Plan(
    val steps: List<Step>,
    /** What is reported once it worked; null to report the last step. */
    val say: String? = null,
    /** What has to be true at the end. */
    val proof: Expect = Expect.Nothing,
    /** What "it" means from now on. */
    val about: String? = null,
    /** Makes the reply out of what the last step found out. */
    val tell: ((String) -> String)? = null,
)
