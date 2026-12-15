package com.github.libretube.ui.models

import android.util.Log
import android.util.LruCache
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.libretube.api.MediaServiceRepository
import com.github.libretube.api.SubscriptionHelper
import com.github.libretube.api.obj.StreamItem
import com.github.libretube.api.obj.Streams
import com.github.libretube.constants.PreferenceKeys
import com.github.libretube.extensions.TAG
import com.github.libretube.helpers.PreferenceHelper
import com.github.libretube.repo.FeedRefresh
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Holds the list of shorts, the already loaded stream infos and the paging state.
 * Lives in the activity scope so that the position and the loaded data survive switching tabs.
 */
class ShortsViewModel : ViewModel() {
    private val _shorts = MutableLiveData<List<StreamItem>>(emptyList())
    val shorts: LiveData<List<StreamItem>> = _shorts

    private val _loading = MutableLiveData(false)
    val loading: LiveData<Boolean> = _loading

    /**
     * Emits the id of a video as soon as its [Streams] have been loaded (e.g. to show the like count).
     */
    private val _streamsLoaded = MutableLiveData<String>()
    val streamsLoaded: LiveData<String> = _streamsLoaded

    var currentPosition = 0
    var savedPlaybackPositionMs = 0L
    var muted: Boolean? = null

    private var initialLoadDone = false
    private var loadMoreJob: kotlinx.coroutines.Job? = null
    private var searchNextPage: String? = null
    private var discoverExhausted = false
    private var loadedDiscoverPages = 0

    // only a few entries are kept, since each Streams object holds all available formats
    private val streamsCache = object : LruCache<String, Streams>(CACHE_SIZE) {}
    private val inFlight = HashMap<String, Deferred<Streams?>>()

    private val source: String
        get() = PreferenceHelper.getString(PreferenceKeys.SHORTS_SOURCE, "both")

    fun getCachedStreams(videoId: String): Streams? = streamsCache.get(videoId)

    /**
     * Load the first batch of shorts. Does nothing if they've been loaded already.
     */
    fun loadInitial() {
        if (initialLoadDone || _loading.value == true) return
        _loading.value = true

        viewModelScope.launch {
            val items = LinkedHashMap<String, StreamItem>()
            try {
                if (source != SOURCE_DISCOVER) {
                    fetchSubscriptionShorts().forEach { items.putIfAbsent(it.url.orEmpty(), it) }
                }
                if (source != SOURCE_SUBSCRIPTIONS) {
                    // fill the feed up with some discovered shorts, so that it never ends right away
                    fetchDiscoverPage().forEach { items.putIfAbsent(it.url.orEmpty(), it) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG(), e.stackTraceToString())
            }
            initialLoadDone = true
            _shorts.value = items.values.toList()
            _loading.value = false
        }
    }

    /**
     * Load more discovered shorts once the user is close to the end of the list.
     */
    fun onPositionChanged(position: Int) {
        currentPosition = position
        val size = _shorts.value?.size ?: return
        if (position < size - LOAD_MORE_THRESHOLD) return
        if (source == SOURCE_SUBSCRIPTIONS || discoverExhausted) return
        if (loadMoreJob?.isActive == true) return

        loadMoreJob = viewModelScope.launch {
            val newItems = try {
                fetchDiscoverPage()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG(), e.stackTraceToString())
                return@launch
            }
            val current = _shorts.value.orEmpty()
            val knownIds = current.mapTo(HashSet()) { it.url }
            val fresh = newItems.filter { it.url !in knownIds }
            if (fresh.isNotEmpty()) _shorts.value = current + fresh
        }
    }

    /**
     * Load the streams of the given short in the background and cache them.
     * Concurrent requests for the same video share a single network call.
     */
    suspend fun getStreams(videoId: String): Streams? {
        streamsCache.get(videoId)?.let { return it }

        val deferred = synchronized(inFlight) {
            inFlight.getOrPut(videoId) {
                viewModelScope.async(Dispatchers.IO) {
                    try {
                        MediaServiceRepository.instance.getStreams(videoId).also {
                            streamsCache.put(videoId, it)
                            _streamsLoaded.postValue(videoId)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG(), "failed to load streams of $videoId: $e")
                        null
                    } finally {
                        synchronized(inFlight) { inFlight.remove(videoId) }
                    }
                }
            }
        }
        return deferred.await()
    }

    /**
     * Prefetch the stream infos of the shorts following [position].
     */
    fun prefetchAround(position: Int) {
        val list = _shorts.value ?: return
        val count = PreferenceHelper.getString(PreferenceKeys.SHORTS_PREFETCH_COUNT, "2")
            .toIntOrNull() ?: 2

        // the current one always needs to be loaded, the others are optional
        for (index in position..(position + count)) {
            val id = list.getOrNull(index)?.url ?: continue
            if (streamsCache.get(id) == null) viewModelScope.launch { getStreams(id) }
        }
    }

    private suspend fun fetchSubscriptionShorts(): List<StreamItem> = withContext(Dispatchers.IO) {
        SubscriptionHelper.getFeed(FeedRefresh.Automatically)
            .filter { it.isShort && it.url != null && !it.isUpcoming }
    }

    private suspend fun fetchDiscoverPage(): List<StreamItem> = withContext(Dispatchers.IO) {
        val repo = MediaServiceRepository.instance
        val found = mutableListOf<StreamItem>()

        // a single result page often contains only few shorts, so a few pages are merged
        var pagesLoaded = 0
        while (found.size < MIN_ITEMS_PER_LOAD && pagesLoaded < MAX_PAGES_PER_LOAD && !discoverExhausted) {
            val result = if (loadedDiscoverPages == 0 || searchNextPage == null) {
                repo.getSearchResults(DISCOVER_QUERY, "videos")
            } else {
                repo.getSearchResultsNextPage(DISCOVER_QUERY, "videos", searchNextPage!!)
            }
            loadedDiscoverPages++
            pagesLoaded++
            searchNextPage = result.nextpage
            if (result.nextpage == null) discoverExhausted = true

            found += result.items
                .filter { it.type == StreamItem.TYPE_STREAM }
                .map { it.toStreamItem() }
                .filter { it.url != null && (it.isShort || (it.duration ?: 0L) in 1..MAX_SHORT_DURATION_SECONDS) }
        }
        found
    }

    companion object {
        const val SOURCE_SUBSCRIPTIONS = "subscriptions"
        const val SOURCE_DISCOVER = "discover"

        private const val DISCOVER_QUERY = "#shorts"
        private const val CACHE_SIZE = 8
        private const val LOAD_MORE_THRESHOLD = 4
        private const val MIN_ITEMS_PER_LOAD = 8
        private const val MAX_PAGES_PER_LOAD = 3
        private const val MAX_SHORT_DURATION_SECONDS = 60L
    }
}
