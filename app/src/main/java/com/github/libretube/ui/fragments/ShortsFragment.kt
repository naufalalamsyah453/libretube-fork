package com.github.libretube.ui.fragments

import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.core.net.toUri
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.github.libretube.R
import com.github.libretube.api.obj.StreamItem
import com.github.libretube.api.obj.Streams
import com.github.libretube.constants.IntentData
import com.github.libretube.constants.PreferenceKeys
import com.github.libretube.databinding.FragmentShortsBinding
import com.github.libretube.extensions.TAG
import com.github.libretube.extensions.updateIfChanged
import com.github.libretube.helpers.DownloadHelper
import com.github.libretube.helpers.IntentHelper
import com.github.libretube.helpers.NavigationHelper
import com.github.libretube.helpers.PlayerHelper
import com.github.libretube.helpers.PreferenceHelper
import com.github.libretube.player.SabrMediaSource
import com.github.libretube.player.manifest.SabrManifest
import com.github.libretube.ui.adapters.ShortsActionListener
import com.github.libretube.ui.adapters.ShortsAdapter
import com.github.libretube.ui.dialogs.AddToPlaylistDialog
import com.github.libretube.ui.models.CommentsViewModel
import com.github.libretube.ui.models.CommonPlayerViewModel
import com.github.libretube.ui.models.ShortsViewModel
import com.github.libretube.ui.sheets.CommentsSheet
import com.github.libretube.util.YoutubeHlsPlaylistParser
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Vertical, swipeable feed of YouTube shorts.
 *
 * Performance notes:
 *  - only two [ExoPlayer] instances exist: the active one and a standby one which prepares the next short
 *  - the views of the pager are light-weight, the player is attached only to the visible page
 *  - stream infos are fetched ahead of time and shared through the [ShortsViewModel] cache
 *  - both players are released as soon as the page isn't visible anymore
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class ShortsFragment : Fragment(R.layout.fragment_shorts), ShortsActionListener {
    private var _binding: FragmentShortsBinding? = null
    private val binding get() = _binding!!

    private val viewModel: ShortsViewModel by activityViewModels()
    private val commentsViewModel: CommentsViewModel by activityViewModels()
    private val commonPlayerViewModel: CommonPlayerViewModel by activityViewModels()

    private lateinit var adapter: ShortsAdapter
    private var innerRecyclerView: RecyclerView? = null

    private var activePlayer: ExoPlayer? = null
    private var standbyPlayer: ExoPlayer? = null
    private var activeVideoId: String? = null
    private var standbyVideoId: String? = null

    private var playbackJob: Job? = null
    private var preloadJob: Job? = null
    private var progressJob: Job? = null

    private var attachedHolder: ShortsAdapter.ShortViewHolder? = null
    private var pageCallbackRegistered = false

    private val endAction get() = PreferenceHelper.getString(PreferenceKeys.SHORTS_END_ACTION, "loop")

    private val pageChangeCallback = object : ViewPager2.OnPageChangeCallback() {
        override fun onPageSelected(position: Int) = onShortSelected(position)
    }

    /**
     * Attaches the player to the page as soon as the view of the current page exists.
     */
    private val childAttachListener = object : RecyclerView.OnChildAttachStateChangeListener {
        override fun onChildViewAttachedToWindow(view: View) {
            val holder = innerRecyclerView?.getChildViewHolder(view) as? ShortsAdapter.ShortViewHolder
            if (holder != null && holder.bindingAdapterPosition == viewModel.currentPosition) {
                attachPlayerTo(holder)
            }
        }

        override fun onChildViewDetachedFromWindow(view: View) = Unit
    }

    private val playerListener = object : Player.Listener {
        override fun onRenderedFirstFrame() {
            attachedHolder?.showVideoFrame()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            attachedHolder?.setPaused(!isPlaying && activePlayer?.playWhenReady == false)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED && endAction == "next") {
                scrollToNext()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.e(TAG(), error.stackTraceToString())
            context?.let { Toast.makeText(it, R.string.shorts_playback_error, Toast.LENGTH_SHORT).show() }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        _binding = FragmentShortsBinding.bind(view)

        adapter = ShortsAdapter(
            listener = this,
            likeCountProvider = { id -> viewModel.getCachedStreams(id)?.likes },
            isMuted = { isMuted }
        )

        binding.pager.orientation = ViewPager2.ORIENTATION_VERTICAL
        binding.pager.adapter = adapter
        // keep exactly one page on each side laid out, bigger values only cost memory here
        binding.pager.offscreenPageLimit = 1

        innerRecyclerView = binding.pager.getChildAt(0) as? RecyclerView
        innerRecyclerView?.addOnChildAttachStateChangeListener(childAttachListener)
        // pages are of identical size, so the layout never changes because of the content
        innerRecyclerView?.setHasFixedSize(true)

        viewModel.shorts.observe(viewLifecycleOwner) { shorts ->
            val hadItems = adapter.itemCount > 0
            adapter.submitList(shorts) {
                binding.emptyText.isVisible = shorts.isEmpty() && viewModel.loading.value != true
                if (shorts.isNotEmpty() && !hadItems) {
                    val position = viewModel.currentPosition.coerceIn(0, shorts.lastIndex)
                    binding.pager.setCurrentItem(position, false)
                    onShortSelected(position)
                }
            }
        }

        viewModel.loading.observe(viewLifecycleOwner) { loading ->
            binding.loading.isVisible = loading && adapter.itemCount == 0
            if (loading) binding.emptyText.isVisible = false
        }

        viewModel.streamsLoaded.observe(viewLifecycleOwner) { adapter.notifyLikesChanged(it) }

        viewModel.loadInitial()
    }

    override fun onStart() {
        super.onStart()
        createPlayers()
        binding.pager.registerOnPageChangeCallback(pageChangeCallback)
        pageCallbackRegistered = true

        if (adapter.itemCount > 0) {
            onShortSelected(viewModel.currentPosition.coerceIn(0, adapter.itemCount - 1), resume = true)
        }
        startProgressUpdates()
    }

    override fun onStop() {
        super.onStop()
        progressJob?.cancel()
        playbackJob?.cancel()
        preloadJob?.cancel()
        if (pageCallbackRegistered) {
            _binding?.pager?.unregisterOnPageChangeCallback(pageChangeCallback)
            pageCallbackRegistered = false
        }
        viewModel.savedPlaybackPositionMs = activePlayer?.currentPosition ?: 0L
        attachedHolder?.playerView?.player = null
        attachedHolder = null
        releasePlayers()
        dismissCommentsSheet()
    }

    override fun onDestroyView() {
        innerRecyclerView?.removeOnChildAttachStateChangeListener(childAttachListener)
        innerRecyclerView = null
        _binding = null
        super.onDestroyView()
    }

    // region player handling

    private val isMuted: Boolean
        get() = viewModel.muted
            ?: PreferenceHelper.getBoolean(PreferenceKeys.SHORTS_START_MUTED, false)

    private fun createPlayer(): ExoPlayer {
        val context = requireContext()
        val maxQuality = PreferenceHelper.getString(PreferenceKeys.SHORTS_MAX_QUALITY, "720")
            .toIntOrNull() ?: 720
        // shorts are usually vertical (e.g. 720x1280), so the limit is applied to the longer side
        val maxSide = maxQuality * 16 / 9

        val trackSelector = DefaultTrackSelector(context).apply {
            parameters = buildUponParameters()
                .setMaxVideoSize(maxSide, maxSide)
                .build()
        }
        return PlayerHelper.createPlayer(context, trackSelector).apply {
            volume = if (isMuted) 0f else 1f
            repeatMode = repeatModeForPreference()
            addListener(playerListener)
        }
    }

    private fun repeatModeForPreference() =
        if (endAction == "loop") Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF

    private fun createPlayers() {
        if (activePlayer != null) return
        activePlayer = createPlayer()
        standbyPlayer = createPlayer()
        activeVideoId = null
        standbyVideoId = null
    }

    private fun releasePlayers() {
        activePlayer?.apply {
            removeListener(playerListener)
            release()
        }
        standbyPlayer?.apply {
            removeListener(playerListener)
            release()
        }
        activePlayer = null
        standbyPlayer = null
        activeVideoId = null
        standbyVideoId = null
    }

    private fun onShortSelected(position: Int, resume: Boolean = false) {
        val item = adapter.currentList.getOrNull(position) ?: return
        val videoId = item.url ?: return
        val player = activePlayer ?: return
        // the page might get reported more than once, e.g. when restoring the position
        if (!resume && activeVideoId == videoId) return

        viewModel.onPositionChanged(position)
        viewModel.prefetchAround(position)

        if (!resume) {
            commentsViewModel.reset()
            dismissCommentsSheet()
        }

        playbackJob?.cancel()
        attachedHolder?.apply {
            playerView.player = null
            resetPlaybackUi()
        }
        attachedHolder = null

        val resumePosition = if (resume && activeVideoId == null) viewModel.savedPlaybackPositionMs else 0L
        activeVideoId = videoId

        if (standbyVideoId == videoId && standbyPlayer != null) {
            // the short has been prepared in the background, so it can start instantly
            val previous = player
            activePlayer = standbyPlayer
            standbyPlayer = previous
            standbyVideoId = null
            previous.stop()
            previous.clearMediaItems()
            activePlayer?.apply {
                repeatMode = repeatModeForPreference()
                volume = if (isMuted) 0f else 1f
                seekTo(0)
                playWhenReady = true
            }
        } else {
            player.stop()
            player.clearMediaItems()
            playbackJob = viewLifecycleOwner.lifecycleScope.launch {
                val streams = viewModel.getStreams(videoId)
                if (streams == null || activeVideoId != videoId) {
                    if (streams == null && activeVideoId == videoId) {
                        Toast.makeText(requireContext(), R.string.shorts_playback_error, Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }
                val active = activePlayer ?: return@launch
                if (!prepare(active, videoId, streams)) return@launch
                if (resumePosition > 0) active.seekTo(resumePosition)
                active.playWhenReady = true
            }
        }

        innerRecyclerView?.post { attachPlayerToCurrentHolder(position) }
        preloadNext(position + 1)
    }

    private fun attachPlayerToCurrentHolder(position: Int) {
        val holder = innerRecyclerView?.findViewHolderForAdapterPosition(position) as? ShortsAdapter.ShortViewHolder
            ?: return // the child attach listener takes over once the view exists
        attachPlayerTo(holder)
    }

    private fun attachPlayerTo(holder: ShortsAdapter.ShortViewHolder) {
        if (attachedHolder === holder && holder.playerView.player === activePlayer) return
        attachedHolder?.playerView?.player = null
        attachedHolder = holder
        holder.playerView.player = activePlayer
        holder.setPaused(activePlayer?.playWhenReady == false)
        // the first frame may already have been rendered while no surface was attached
        if (activePlayer?.playbackState == Player.STATE_READY && activePlayer?.isPlaying == true) {
            holder.showVideoFrame()
        }
    }

    private fun preloadNext(position: Int) {
        preloadJob?.cancel()
        if (!PreferenceHelper.getBoolean(PreferenceKeys.SHORTS_PRELOAD_NEXT, true)) return

        val videoId = adapter.currentList.getOrNull(position)?.url ?: return
        val standby = standbyPlayer ?: return
        if (standbyVideoId == videoId) return

        standby.stop()
        standby.clearMediaItems()
        standbyVideoId = videoId

        preloadJob = viewLifecycleOwner.lifecycleScope.launch {
            val streams = viewModel.getStreams(videoId)
            if (streams == null || standbyVideoId != videoId) {
                if (standbyVideoId == videoId) standbyVideoId = null
                return@launch
            }
            // wait until the current short has started, to not compete with it for bandwidth
            while (isActive && activePlayer?.playbackState == Player.STATE_BUFFERING) delay(100)

            val player = standbyPlayer ?: return@launch
            if (standbyVideoId != videoId) return@launch
            player.playWhenReady = false
            if (!prepare(player, videoId, streams)) standbyVideoId = null
        }
    }

    /**
     * @return whether a playable source was found
     */
    private fun prepare(player: ExoPlayer, videoId: String, streams: Streams): Boolean {
        val context = requireContext()
        val playableVideoStreams = streams.videoStreams.filter { it.url?.startsWith("sabr://") != true }
        when {
            !streams.isLive && streams.serverAbrStreamingUrl != null &&
                streams.videoPlaybackUstreamerConfig != null -> {
                val mediaItem = MediaItem.Builder()
                    .setUri(streams.serverAbrStreamingUrl.toUri())
                    .setMimeType("application/vnd.yt-ump")
                    .build()
                val source = SabrMediaSource.Factory(SabrManifest(videoId, streams)).createMediaSource(mediaItem)
                player.setMediaSource(source)
            }

            !streams.isLive && playableVideoStreams.isNotEmpty() -> {
                val dashUri = PlayerHelper.createDashSource(
                    streams.copy(videoStreams = playableVideoStreams),
                    context
                )
                player.setMediaItem(
                    MediaItem.Builder().setUri(dashUri).setMimeType(MimeTypes.APPLICATION_MPD).build()
                )
            }

            streams.hls != null -> {
                val factory = HlsMediaSource.Factory(DefaultDataSource.Factory(context))
                    .setPlaylistParserFactory(YoutubeHlsPlaylistParser.Factory())
                val mediaItem = MediaItem.Builder()
                    .setUri(streams.hls.toUri())
                    .setMimeType(MimeTypes.APPLICATION_M3U8)
                    .build()
                player.setMediaSource(factory.createMediaSource(mediaItem))
            }

            else -> return false
        }
        player.prepare()
        return true
    }

    private fun scrollToNext() {
        val next = binding.pager.currentItem + 1
        if (next < adapter.itemCount) binding.pager.setCurrentItem(next, true)
    }

    private fun startProgressUpdates() {
        progressJob?.cancel()
        progressJob = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive) {
                val player = activePlayer
                val duration = player?.duration ?: C.TIME_UNSET
                if (player != null && duration != C.TIME_UNSET && duration > 0 && player.isPlaying) {
                    attachedHolder?.setProgress((player.currentPosition * 1000 / duration).toInt())
                }
                delay(PROGRESS_UPDATE_INTERVAL_MS)
            }
        }
    }

    // endregion

    // region actions

    override fun onTogglePlayback() {
        val player = activePlayer ?: return
        player.playWhenReady = !player.playWhenReady
        attachedHolder?.setPaused(!player.playWhenReady)
    }

    override fun onToggleMute() {
        val muted = !isMuted
        viewModel.muted = muted
        val volume = if (muted) 0f else 1f
        activePlayer?.volume = volume
        standbyPlayer?.volume = volume
        adapter.notifyMuteChanged()
    }

    override fun onOpenComments(item: StreamItem) {
        val videoId = item.url ?: return
        // limit the sheet's height, so that the video stays partly visible
        commonPlayerViewModel.maxSheetHeightPx = (resources.displayMetrics.heightPixels * COMMENTS_SHEET_HEIGHT_RATIO).toInt()
        commentsViewModel.videoIdLiveData.updateIfChanged(videoId)

        parentFragmentManager.setFragmentResultListener(
            CommentsSheet.HANDLE_LINK_REQUEST_KEY,
            viewLifecycleOwner
        ) { _, bundle ->
            bundle.getString(IntentData.url)?.let {
                IntentHelper.openLinkFromHref(requireContext(), childFragmentManager, it)
            }
        }

        CommentsSheet()
            .apply { arguments = bundleOf(IntentData.channelAvatar to item.uploaderAvatar) }
            .show(childFragmentManager)
    }

    override fun onBookmark(item: StreamItem) {
        AddToPlaylistDialog().apply {
            arguments = bundleOf(IntentData.videoInfo to item)
        }.show(childFragmentManager, AddToPlaylistDialog::class.java.name)
    }

    override fun onDownload(item: StreamItem) {
        val videoId = item.url ?: return
        DownloadHelper.startDownloadDialog(requireContext(), childFragmentManager, videoId)
    }

    override fun onOpenChannel(item: StreamItem) {
        NavigationHelper.navigateChannel(requireContext(), item.uploaderUrl)
    }

    private fun dismissCommentsSheet() {
        childFragmentManager.fragments
            .filterIsInstance<CommentsSheet>()
            .forEach { it.dismissAllowingStateLoss() }
    }

    // endregion

    companion object {
        private const val PROGRESS_UPDATE_INTERVAL_MS = 200L
        private const val COMMENTS_SHEET_HEIGHT_RATIO = 0.7f
    }
}
