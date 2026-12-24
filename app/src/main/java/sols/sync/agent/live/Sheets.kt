package sols.sync.agent.live

import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch
import sols.sync.R
import sols.sync.agent.session.LiveEvent
import sols.sync.agent.session.Phase
import sols.sync.agent.brain.GeminiNano
import sols.sync.agent.brain.NanoModel

abstract class LiveSheet(private val layout: Int) : BottomSheetDialogFragment() {
    protected val live: LiveViewModel by lazy { ViewModelProvider(requireActivity())[LiveViewModel::class.java] }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, saved: Bundle?): View =
        inflater.inflate(layout, container, false)

    /** Two quick taps must not open two sheets. */
    fun showOnce(manager: FragmentManager) {
        val tag = javaClass.name
        if (!manager.isStateSaved && manager.findFragmentByTag(tag) == null) showNow(manager, tag)
    }
}

/** What happened so far, with pictures, and the choice of model. */
class StepsSheet : LiveSheet(R.layout.sheet_steps) {
    override fun onViewCreated(view: View, saved: Bundle?) {
        val list = view.findViewById<RecyclerView>(R.id.steps)
        val empty = view.findViewById<View>(R.id.empty)
        val adapter = StepsAdapter()
        list.layoutManager = LinearLayoutManager(requireContext()).apply { stackFromEnd = true }
        list.adapter = adapter
        ViewCompat.setOnApplyWindowInsetsListener(list) { v, insets ->
            v.updatePadding(bottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom + v.paddingTop)
            insets
        }
        viewLifecycleOwner.lifecycleScope.launch {
            live.session.state.collect { s ->
                empty.isVisible = s.log.isEmpty()
                val follow = !list.canScrollVertically(1)
                adapter.submitList(s.log) { if (follow && s.log.isNotEmpty()) list.scrollToPosition(s.log.size - 1) }
            }
        }
        val model = view.findViewById<MaterialButton>(R.id.btn_model)
        model.setOnClickListener { pickModel() }
        // Antigravity's model is chosen on the computer.
        model.isEnabled = !live.usesAntigravity
        viewLifecycleOwner.lifecycleScope.launch { live.model.collect { model.text = it } }
    }

    private fun pickModel() {
        viewLifecycleOwner.lifecycleScope.launch {
            val offered = live.nano.offered()
            if (offered.isEmpty()) return@launch say("No model is available right now. Try again in a moment.")
            val labels = offered.map { (model, state) ->
                val about = when (state) {
                    is GeminiNano.Availability.Ready -> model.description
                    is GeminiNano.Availability.Downloading -> "Downloading now. ${model.description}"
                    else -> "Needs a download. ${model.description}"
                }
                SpannableString("${model.title}\n$about").apply {
                    setSpan(RelativeSizeSpan(0.8f), model.title.length, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }.toTypedArray<CharSequence>()
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("Select a model")
                .setSingleChoiceItems(labels, offered.indexOfFirst { it.first == live.nano.selected }) { dialog, i ->
                    dialog.dismiss()
                    val (model, state) = offered[i]
                    if (state is GeminiNano.Availability.Ready) live.chooseModel(model, true, ::say) else confirmDownload(model)
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun confirmDownload(model: NanoModel) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Download ${model.title}?")
            .setMessage("The model is large, so use Wi-Fi if you can. You can keep using the current one meanwhile.")
            .setPositiveButton("Download") { _, _ -> live.chooseModel(model, false, ::say) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** A download may end after the sheet is gone. */
    private fun say(text: String) {
        view?.let { Snackbar.make(it, text, Snackbar.LENGTH_LONG).show() }
    }
}

/** For when talking isn't possible. */
class TypeSheet : LiveSheet(R.layout.sheet_type) {
    private var quieted = false
    private var sent = false

    override fun onViewCreated(view: View, saved: Bundle?) {
        // Listening while someone types would only pick up the room.
        if (saved == null && live.session.state.value.phase in setOf(Phase.LISTENING, Phase.SPEAKING)) {
            quieted = true
            live.send(LiveEvent.MicTapped)
        }
        val input = view.findViewById<EditText>(R.id.input)
        val send = view.findViewById<View>(R.id.btn_send)
        fun submit() {
            if (input.text.isBlank()) return
            sent = true
            live.send(LiveEvent.Typed(input.text.toString()))
            dismiss()
        }
        send.isEnabled = input.text.isNotBlank()
        input.doAfterTextChanged { send.isEnabled = !it.isNullOrBlank() }
        input.setOnEditorActionListener { _, id, _ -> (id == EditorInfo.IME_ACTION_SEND).also { if (it) submit() } }
        send.setOnClickListener { submit() }
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            // The window already ends at the keyboard.
            val typing = insets.isVisible(WindowInsetsCompat.Type.ime())
            v.updatePadding(bottom = if (typing) 0 else insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom)
            insets
        }
        (dialog as? BottomSheetDialog)?.behavior?.apply { state = BottomSheetBehavior.STATE_EXPANDED; skipCollapsed = true }
        @Suppress("DEPRECATION")
        dialog?.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        input.requestFocus()
    }

    override fun onDismiss(dialog: android.content.DialogInterface) {
        super.onDismiss(dialog)
        if (quieted && !sent && live.session.state.value.phase == Phase.PAUSED && activity?.isChangingConfigurations == false) {
            live.send(LiveEvent.MicTapped)
        }
    }
}
