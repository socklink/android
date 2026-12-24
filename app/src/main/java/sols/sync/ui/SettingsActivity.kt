package sols.sync.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.radiobutton.MaterialRadioButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import sols.sync.R
import sols.sync.SyncApp
import sols.sync.agent.AssistantChoice
import sols.sync.agent.antigravity.Antigravity
import sols.sync.agent.desktop.DesktopLink
import sols.sync.system.TrustedPeersStore

/** Settings for the whole app: who SockAI works with, and signing in to Antigravity on each computer. */
class SettingsActivity : AppCompatActivity() {
    private val model: SettingsViewModel by viewModels()
    private lateinit var computers: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_settings)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.settings_root)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        computers = findViewById(R.id.computers)
        findViewById<View>(R.id.row_nano).setOnClickListener { choose(AssistantChoice.NANO) }
        findViewById<View>(R.id.row_antigravity).setOnClickListener { choose(AssistantChoice.ANTIGRAVITY) }
        showChoice()
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { model.rows.collect(::showComputers) } }
    }

    override fun onStart() {
        super.onStart()
        if (AssistantChoice.get(this) == AssistantChoice.ANTIGRAVITY) model.check()
    }

    private fun choose(choice: AssistantChoice) {
        if (choice == AssistantChoice.get(this)) return
        AssistantChoice.set(this, choice)
        showChoice()
        if (choice == AssistantChoice.ANTIGRAVITY) model.check()
    }

    private fun showChoice() {
        val antigravity = AssistantChoice.get(this) == AssistantChoice.ANTIGRAVITY
        findViewById<MaterialRadioButton>(R.id.rb_nano).isChecked = !antigravity
        findViewById<MaterialRadioButton>(R.id.rb_antigravity).isChecked = antigravity
        findViewById<View>(R.id.antigravity_section).isVisible = antigravity
    }

    private fun showComputers(rows: List<SettingsViewModel.Row>) {
        findViewById<View>(R.id.no_computers).isVisible = rows.isEmpty()
        while (computers.childCount > rows.size) computers.removeViewAt(computers.childCount - 1)
        while (computers.childCount < rows.size) layoutInflater.inflate(R.layout.item_antigravity, computers)
        rows.forEachIndexed { i, row ->
            val view = computers.getChildAt(i)
            view.findViewById<TextView>(R.id.name).text = row.name
            view.findViewById<TextView>(R.id.status).text = row.text
            view.findViewById<View>(R.id.ready).isVisible = row.ready
            view.findViewById<View>(R.id.busy).isVisible = row.busy
            view.findViewById<MaterialButton>(R.id.action).apply {
                isVisible = row.action != null
                text = row.action?.label
                setOnClickListener { row.action?.let { model.act(row.id, it) } }
            }
        }
    }

    companion object {
        fun start(context: Context) = context.startActivity(Intent(context, SettingsActivity::class.java))
    }
}

/** Keeps a sign-in going while the user is at the computer or the phone is turned. */
class SettingsViewModel(app: Application) : AndroidViewModel(app) {
    enum class Action(val label: String) { SIGN_IN("Sign in"), CANCEL("Cancel"), RETRY("Check again") }

    data class Row(
        val id: String, val name: String, val text: String,
        val ready: Boolean = false, val busy: Boolean = false, val action: Action? = null,
    )

    private val _rows = MutableStateFlow(emptyList<Row>())
    val rows: StateFlow<List<Row>> = _rows
    private val jobs = HashMap<String, Job>()

    /** Asks every paired computer, except those that are being worked on. */
    fun check() {
        val peers = TrustedPeersStore(getApplication()).all()
        val known = _rows.value.associateBy { it.id }
        _rows.value = peers.map { known[it.deviceId] ?: Row(it.deviceId, it.name, "") }
        peers.forEach { if (jobs[it.deviceId]?.isActive != true) work(it.deviceId) { computer -> showStatus(it.deviceId, computer) } }
    }

    fun act(id: String, action: Action) {
        val before = jobs[id]
        before?.cancel()
        work(id) { computer ->
            before?.join()
            if (action == Action.SIGN_IN) {
                show(id) { it.copy(text = "Finish signing in with Google in the browser that opened on your computer.", busy = true, action = Action.CANCEL) }
                computer.signIn()
            }
            showStatus(id, computer)
        }
    }

    private suspend fun showStatus(id: String, computer: Antigravity) {
        show(id) { it.copy(text = "Checking…", ready = false, busy = true, action = null) }
        val status = computer.status()
        show(id) {
            val row = it.copy(ready = false, busy = false, action = null)
            when {
                !status.installed -> row.copy(text = "The Antigravity CLI (agy) isn’t installed on this computer.", action = Action.RETRY)
                !status.signedIn -> row.copy(text = "Signed out", action = Action.SIGN_IN)
                else -> row.copy(text = listOf("Signed in", status.version).filter(String::isNotBlank).joinToString(" · "), ready = true)
            }
        }
    }

    private fun work(id: String, block: suspend (Antigravity) -> Unit) {
        jobs[id] = viewModelScope.launch {
            val computer = Antigravity { DesktopLink(getApplication<SyncApp>(), id).open() }
            try {
                block(computer)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val why = e.localizedMessage ?: "Something went wrong."
                show(id) { it.copy(text = why, ready = false, busy = false, action = Action.RETRY) }
            } finally {
                // The computer stops what is still running once the connection is gone.
                computer.close()
            }
        }
    }

    private fun show(id: String, change: (Row) -> Row) {
        _rows.value = _rows.value.map { if (it.id == id) change(it) else it }
    }
}
