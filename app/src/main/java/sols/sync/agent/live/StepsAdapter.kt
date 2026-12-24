package sols.sync.agent.live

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
import sols.sync.agent.desktop.Shot
import sols.sync.agent.session.LogItem
import sols.sync.agent.session.LogItem.Step.State

/** The history: what was said, what was done and what came of it. */
class StepsAdapter : ListAdapter<LogItem, RecyclerView.ViewHolder>(Diff) {

    private object Diff : DiffUtil.ItemCallback<LogItem>() {
        override fun areItemsTheSame(a: LogItem, b: LogItem) = a.id == b.id
        override fun areContentsTheSame(a: LogItem, b: LogItem) = a == b
        // Rebind in place so a step changing state doesn't flash.
        override fun getChangePayload(a: LogItem, b: LogItem) = Unit
    }

    private class Message(view: View) : RecyclerView.ViewHolder(view) {
        val text: TextView = view.findViewById(R.id.tv_message)
    }

    private class StepCard(view: View) : RecyclerView.ViewHolder(view) {
        val progress: View = view.findViewById(R.id.step_progress)
        val icon: ImageView = view.findViewById(R.id.step_icon)
        val title: TextView = view.findViewById(R.id.step_title)
        val detail: TextView = view.findViewById(R.id.step_detail)
        val image: ImageView = view.findViewById(R.id.step_image)
    }

    override fun getItemViewType(position: Int) = when (getItem(position)) {
        is LogItem.Said -> R.layout.item_live_said
        is LogItem.Replied -> R.layout.item_live_replied
        is LogItem.Step -> R.layout.item_live_step
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(viewType, parent, false)
        return if (viewType == R.layout.item_live_step) StepCard(view) else Message(view)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = getItem(position)) {
            is LogItem.Said -> (holder as Message).text.text = item.text
            is LogItem.Replied -> (holder as Message).text.text = item.text
            is LogItem.Step -> bind(holder as StepCard, item)
        }
    }

    private fun bind(h: StepCard, step: LogItem.Step) {
        h.title.text = step.title
        h.detail.text = step.detail
        h.detail.isVisible = step.detail.isNotBlank() && step.detail != step.title
        h.progress.isVisible = step.state == State.RUNNING
        h.icon.isVisible = step.state != State.RUNNING
        val (icon, label, color) = when (step.state) {
            State.DONE -> Triple(R.drawable.ic_check, "Done", androidx.appcompat.R.attr.colorPrimary)
            State.FAILED -> Triple(R.drawable.ic_close, "Didn't work", androidx.appcompat.R.attr.colorError)
            State.SKIPPED -> Triple(R.drawable.ic_close, "Not run", com.google.android.material.R.attr.colorOutline)
            State.WAITING -> Triple(R.drawable.ic_terminal, "Waiting for your OK", com.google.android.material.R.attr.colorTertiary)
            State.RUNNING -> Triple(R.drawable.ic_check, "Running", androidx.appcompat.R.attr.colorPrimary)
        }
        h.icon.setImageResource(icon)
        h.icon.setColorFilter(MaterialColors.getColor(h.icon, color))
        h.itemView.contentDescription = "${step.title}. $label. ${step.detail}".take(300)
        val picture = (step.image as? Shot)?.bitmap
        h.image.isVisible = picture != null
        h.image.setImageBitmap(picture)
    }
}
