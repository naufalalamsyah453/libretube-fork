package com.github.libretube.ui.adapters

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.github.libretube.R
import com.github.libretube.api.obj.StreamItem
import com.github.libretube.databinding.ItemShortBinding
import com.github.libretube.extensions.formatShort
import com.github.libretube.helpers.ImageHelper

interface ShortsActionListener {
    fun onTogglePlayback()
    fun onOpenComments(item: StreamItem)
    fun onBookmark(item: StreamItem)
    fun onDownload(item: StreamItem)
    fun onToggleMute()
    fun onOpenChannel(item: StreamItem)
}

/**
 * Adapter of the vertical shorts pager. The adapter only binds light-weight views;
 * the actual (heavy) player instances are owned by the fragment and attached to the visible page.
 */
class ShortsAdapter(
    private val listener: ShortsActionListener,
    private val likeCountProvider: (videoId: String) -> Long?,
    private val isMuted: () -> Boolean
) : ListAdapter<StreamItem, ShortsAdapter.ShortViewHolder>(DiffCallback) {

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = getItem(position).url.hashCode().toLong()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ShortViewHolder {
        val binding = ItemShortBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ShortViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ShortViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    override fun onBindViewHolder(holder: ShortViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) {
            super.onBindViewHolder(holder, position, payloads)
            return
        }
        // partial updates must not re-trigger image loading
        if (PAYLOAD_LIKES in payloads) holder.bindLikes(getItem(position))
        if (PAYLOAD_MUTE in payloads) holder.bindMute()
    }

    override fun onViewRecycled(holder: ShortViewHolder) {
        // never keep a player attached to a recycled view
        holder.binding.playerView.player = null
        holder.resetPlaybackUi()
    }

    fun notifyLikesChanged(videoId: String) {
        val position = currentList.indexOfFirst { it.url == videoId }
        if (position >= 0) notifyItemChanged(position, PAYLOAD_LIKES)
    }

    fun notifyMuteChanged() {
        notifyItemRangeChanged(0, itemCount, PAYLOAD_MUTE)
    }

    inner class ShortViewHolder(val binding: ItemShortBinding) : RecyclerView.ViewHolder(binding.root) {
        val playerView: PlayerView get() = binding.playerView

        fun bind(item: StreamItem) {
            binding.title.text = item.title
            binding.channelName.text = item.uploaderName
            binding.channelRow.isVisible = !item.uploaderName.isNullOrEmpty()
            ImageHelper.loadImage(item.thumbnail, binding.thumbnail)
            ImageHelper.loadImage(item.uploaderAvatar, binding.channelAvatar)
            resetPlaybackUi()
            bindLikes(item)
            bindMute()

            binding.root.setOnClickListener { listener.onTogglePlayback() }
            binding.commentsButton.setOnClickListener { listener.onOpenComments(item) }
            binding.bookmarkButton.setOnClickListener { listener.onBookmark(item) }
            binding.downloadButton.setOnClickListener { listener.onDownload(item) }
            binding.muteButton.setOnClickListener { listener.onToggleMute() }
            binding.channelRow.setOnClickListener { listener.onOpenChannel(item) }
        }

        fun bindLikes(item: StreamItem) {
            val likes = item.url?.let(likeCountProvider)
            binding.likeCount.text = if (likes != null && likes >= 0) {
                likes.formatShort()
            } else {
                binding.root.context.getString(R.string.not_available_short)
            }
        }

        fun bindMute() {
            val muted = isMuted()
            binding.muteButton.setImageResource(if (muted) R.drawable.ic_volume_off else R.drawable.ic_volume_up)
            binding.muteButton.contentDescription = binding.root.context.getString(
                if (muted) R.string.unmute else R.string.mute
            )
        }

        fun resetPlaybackUi() {
            binding.thumbnail.visibility = View.VISIBLE
            binding.pauseIcon.visibility = View.GONE
            binding.progress.progress = 0
        }

        fun showVideoFrame() {
            binding.thumbnail.visibility = View.INVISIBLE
        }

        fun setPaused(paused: Boolean) {
            binding.pauseIcon.isVisible = paused
        }

        fun setProgress(permille: Int) {
            binding.progress.progress = permille
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<StreamItem>() {
        override fun areItemsTheSame(oldItem: StreamItem, newItem: StreamItem) = oldItem.url == newItem.url
        override fun areContentsTheSame(oldItem: StreamItem, newItem: StreamItem) = oldItem == newItem
    }

    companion object {
        private const val PAYLOAD_LIKES = "likes"
        private const val PAYLOAD_MUTE = "mute"
    }
}
