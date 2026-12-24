package sols.sync.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import sols.sync.R
import sols.sync.ui.ChatItem.Step.State

class ChatAdapter(
    private val onConfirm: (stepId: Long, allow: Boolean) -> Unit,
) : ListAdapter<ChatItem, RecyclerView.ViewHolder>(Diff) {

    private object Diff : DiffUtil.ItemCallback<ChatItem>() {
        override fun areItemsTheSame(a: ChatItem, b: ChatItem) = a.id == b.id
        override fun areContentsTheSame(a: ChatItem, b: ChatItem) = a == b
        // Rebind in place so a step changing state doesn't flash.
        override fun getChangePayload(a: ChatItem, b: ChatItem) = Unit
    }

    private class Message(view: View) : RecyclerView.ViewHolder(view) {
        val text: TextView? = view.findViewById(R.id.tv_message)
    }

    private class StepCard(view: View) : RecyclerView.ViewHolder(view) {
        val progress: View = view.findViewById(R.id.step_progress)
        val icon: ImageView = view.findViewById(R.id.step_icon)
        val title: TextView = view.findViewById(R.id.step_title)
        val detail: TextView = view.findViewById(R.id.step_detail)
        val image: ImageView = view.findViewById(R.id.step_image)
        val buttons: View = view.findViewById(R.id.step_buttons)
        val allow: View = view.findViewById(R.id.btn_allow)
        val deny: View = view.findViewById(R.id.btn_deny)
    }

    override fun getItemViewType(position: Int) = when (getItem(position)) {
        is ChatItem.User -> R.layout.item_chat_user
        is ChatItem.Assistant -> R.layout.item_chat_assistant
        is ChatItem.Step -> R.layout.item_chat_step
        ChatItem.Thinking -> R.layout.item_chat_thinking
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(viewType, parent, false)
        return if (viewType == R.layout.item_chat_step) StepCard(view) else Message(view)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = getItem(position)) {
            is ChatItem.User -> (holder as Message).text?.text = item.text
            is ChatItem.Assistant -> (holder as Message).text?.text = item.text
            is ChatItem.Step -> bindStep(holder as StepCard, item)
            ChatItem.Thinking -> {}
        }
    }

    private fun bindStep(h: StepCard, step: ChatItem.Step) {
        h.title.text = step.title
        h.detail.text = step.detail
        h.detail.isVisible = step.detail.isNotBlank()

        h.progress.isVisible = step.state == State.RUNNING
        h.icon.isVisible = step.state != State.RUNNING
        val (icon, label, color) = when (step.state) {
            State.DONE -> Triple(R.drawable.ic_check, "Done", androidx.appcompat.R.attr.colorPrimary)
            State.FAILED -> Triple(R.drawable.ic_close, "Failed", androidx.appcompat.R.attr.colorError)
            State.SKIPPED -> Triple(R.drawable.ic_close, "Not run", com.google.android.material.R.attr.colorOutline)
            State.WAITING -> Triple(R.drawable.ic_terminal, "Waiting for your approval", com.google.android.material.R.attr.colorTertiary)
            State.RUNNING -> Triple(0, "Running", androidx.appcompat.R.attr.colorPrimary)
        }
        if (icon != 0) {
            h.icon.setImageResource(icon)
            h.icon.setColorFilter(MaterialColors.getColor(h.icon, color))
        }
        h.itemView.contentDescription = "${step.title}. $label. ${step.detail}".take(300)

        h.image.isVisible = step.image != null
        h.image.setImageBitmap(step.image)

        h.buttons.isVisible = step.state == State.WAITING
        h.allow.setOnClickListener { onConfirm(step.id, true) }
        h.deny.setOnClickListener { onConfirm(step.id, false) }
    }
}
