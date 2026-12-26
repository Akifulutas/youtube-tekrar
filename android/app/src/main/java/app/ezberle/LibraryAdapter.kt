package app.ezberle

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import androidx.core.content.ContextCompat
import app.ezberle.databinding.ItemLibraryBinding

class LibraryAdapter(
    private val context: Context,
    private val onItemClick: (LibraryItem, Int) -> Unit,
    private val onIconClick: (LibraryItem, Int) -> Unit,
    private val onMoreClick: (LibraryItem) -> Unit
) : BaseAdapter() {

    private val labels = TimeUtils.Labels(context)
    private val inflater = LayoutInflater.from(context)
    private var items: List<LibraryItem> = emptyList()
    private var currentUri: String? = null
    private var isPlaying: Boolean = false

    fun submitList(newItems: List<LibraryItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    fun updatePlaybackState(uri: String?, playing: Boolean) {
        if (currentUri != uri || isPlaying != playing) {
            currentUri = uri
            isPlaying = playing
            notifyDataSetChanged()
        }
    }

    override fun getCount(): Int = items.size

    override fun getItem(position: Int): LibraryItem = items[position]

    override fun getItemId(position: Int): Long = items[position].uriString.hashCode().toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val binding = if (convertView == null) {
            ItemLibraryBinding.inflate(inflater, parent, false).also { it.root.tag = it }
        } else {
            convertView.tag as ItemLibraryBinding
        }

        val item = items[position]
        val isActive = item.uriString == currentUri

        binding.libItemCard.setBackgroundResource(
            if (isActive) R.drawable.bg_library_item_active else R.drawable.bg_library_item
        )

        if (isActive) {
            binding.libIconWrap.setBackgroundResource(R.drawable.bg_circle_rose)
            binding.libIcon.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        } else if (item.isVideo) {
            binding.libIconWrap.setBackgroundResource(R.drawable.bg_circle_sage)
            binding.libIcon.setImageResource(R.drawable.ic_video)
        } else {
            binding.libIconWrap.setBackgroundResource(R.drawable.bg_circle_blush)
            binding.libIcon.setImageResource(R.drawable.ic_audio)
        }

        binding.libTitle.text = item.title
        binding.libTitle.setTextColor(
            ContextCompat.getColor(context, if (isActive) R.color.rose_primary else R.color.ink)
        )

        if (item.isVideo) {
            binding.libFormatBadge.text = "MP4"
            binding.libFormatBadge.setBackgroundResource(R.drawable.bg_badge_mp4)
            binding.libFormatBadge.setTextColor(ContextCompat.getColor(context, R.color.sage))
        } else {
            binding.libFormatBadge.text = "MP3"
            binding.libFormatBadge.setBackgroundResource(R.drawable.bg_badge_mp3)
            binding.libFormatBadge.setTextColor(ContextCompat.getColor(context, R.color.rose_primary))
        }

        val metaParts = mutableListOf<String>()
        if (item.durationSec > 0L) {
            TimeUtils.formatTotalDuration(item.durationSec, labels)?.let { metaParts.add(it) }
        }
        if (item.sizeBytes > 0L) {
            metaParts.add(TimeUtils.formatSize(item.sizeBytes, labels.locale))
        }
        if (item.repeats > 1) {
            metaParts.add("${item.repeats}x")
        }
        if (!isActive && item.lastPositionMs > 5_000L) {
            metaParts.add("▸ ${TimeUtils.formatClock(item.lastPositionMs / 1000L)}")
        }
        binding.libMetaText.text = metaParts.joinToString(" · ")

        binding.libIconWrap.contentDescription = context.getString(
            if (isActive && isPlaying) R.string.action_pause else R.string.action_play
        )
        binding.libItemCard.setOnClickListener { onItemClick(item, position) }
        binding.libIconWrap.setOnClickListener { onIconClick(item, position) }
        binding.libMoreBtn.setOnClickListener { onMoreClick(item) }

        return binding.root
    }
}
