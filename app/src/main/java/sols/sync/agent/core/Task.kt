package sols.sync.agent.core

/** One request and everything that happened for it. */
class Task(
    val goal: String,
    /** What was done for earlier requests; their windows are still open. */
    val before: List<String> = emptyList(),
) {
    /** One line per step, for the model. */
    val steps = ArrayList<String>()

    /** What the last step found out, if it did. */
    var info: String? = null

    /** The screen as last seen; null when it has to be looked at first. */
    var seen: Observation? = null
}
