package sols.sync.voice

/** Builds the shell lines the agent sends, so a command can never wedge the desktop's shell. */
object DesktopCommands {
    const val TIMEOUT_SECONDS = 20
    private const val MAX_OUTPUT = 4000

    fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    /**
     * The desktop feeds lines to one long-lived shell. Unwrapped, a program that keeps running
     * or reads stdin blocks every later command, so it gets a time limit and no stdin.
     */
    fun wrap(command: String, os: String): String = when (family(os)) {
        Family.WINDOWS -> command.lines().joinToString(" & ")
        else -> {
            val limit = if (family(os) == Family.LINUX) "timeout $TIMEOUT_SECONDS " else ""
            "sh -c " + quote(
                "cd; f=\$(mktemp); ${limit}sh -c ${quote(command)} </dev/null >\"\$f\" 2>&1; c=\$?; " +
                    "head -c $MAX_OUTPUT \"\$f\"; rm -f \"\$f\"; [ \$c -eq 0 ] || echo \"[exit code \$c]\""
            )
        }
    }

    /** Only launches installed applications: the name is data, never shell code. */
    fun openApp(name: String, os: String): String {
        val safe = name.filter { it.isLetterOrDigit() || it in " ._-" }.trim().trimStart('-')
        return when (family(os)) {
            Family.WINDOWS -> "start \"\" \"$safe\""
            Family.MAC -> "open -a ${quote(safe)}"
            Family.LINUX -> "sh -c ${quote(LAUNCH_SCRIPT)} sh ${quote(safe)}"
        }
    }

    enum class Family { LINUX, MAC, WINDOWS }

    fun family(os: String): Family = when {
        os.contains("win", true) && !os.contains("darwin", true) -> Family.WINDOWS
        os.contains("mac", true) || os.contains("darwin", true) -> Family.MAC
        else -> Family.LINUX
    }

    /**
     * Finds a .desktop entry by exact name, partial name, file name or keywords ignoring spaces
     * ("vs code" is the keyword "vscode"), then by all words ("code editor"). Lists what is
     * installed when nothing fits.
     */
    private val LAUNCH_SCRIPT = """
        n="${'$'}1"
        list() { find "${'$'}HOME/.local/share/applications" /usr/local/share/applications /usr/share/applications /var/lib/snapd/desktop/applications /var/lib/flatpak/exports/share/applications "${'$'}HOME/.local/share/flatpak/exports/share/applications" -name "*.desktop" 2>/dev/null; }
        pick() { list | while IFS= read -r f; do grep -qi "^NoDisplay=true" "${'$'}f" && continue; if "${'$'}@" "${'$'}f"; then echo "${'$'}f"; break; fi; done; }
        exact() { grep -m1 "^Name=" "${'$'}1" | cut -d= -f2- | grep -qixF -- "${'$'}n"; }
        part() { grep -m1 "^Name=" "${'$'}1" | cut -d= -f2- | grep -qiF -- "${'$'}n"; }
        about() { basename "${'$'}1" .desktop; grep -E "^(Name|GenericName|Keywords)=" "${'$'}1" | cut -d= -f2-; }
        squash() { tr "[:upper:]" "[:lower:]" | tr -cd "[:alnum:];\n"; }
        s=${'$'}(printf %s "${'$'}n" | squash)
        meta() { [ -n "${'$'}s" ] && about "${'$'}1" | squash | grep -qF -- "${'$'}s"; }
        words() { a=${'$'}(about "${'$'}1"); set -f; for w in ${'$'}n; do printf %s "${'$'}a" | grep -qiwF -- "${'$'}w" || return 1; done; [ -n "${'$'}s" ]; }
        f=${'$'}(pick exact); [ -n "${'$'}f" ] || f=${'$'}(pick part); [ -n "${'$'}f" ] || f=${'$'}(pick meta); [ -n "${'$'}f" ] || f=${'$'}(pick words)
        if [ -z "${'$'}f" ]; then echo "✗ No installed app is called ${'$'}n. Installed: ${'$'}(list | while IFS= read -r f; do grep -qi "^NoDisplay=true" "${'$'}f" || grep -m1 "^Name=" "${'$'}f" | cut -d= -f2-; done | sort -u | head -90 | paste -sd, -)"; exit 0; fi
        setsid -f gtk-launch "${'$'}(basename "${'$'}f" .desktop)" >/dev/null 2>&1 </dev/null
        echo "✓ Opened ${'$'}(grep -m1 "^Name=" "${'$'}f" | cut -d= -f2-)"
    """.trimIndent()
}
