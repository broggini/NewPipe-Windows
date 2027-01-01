/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.extract

import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import net.newpipe.desktop.data.Library
import net.newpipe.desktop.data.Subscription
import net.newpipe.desktop.data.Video
import net.newpipe.desktop.player.NothingPlayableException
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.ListExtractor.InfoItemsPage
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.StreamingService
import org.schabi.newpipe.extractor.channel.ChannelInfo
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabInfo
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabs
import org.schabi.newpipe.extractor.comments.CommentsInfo
import org.schabi.newpipe.extractor.comments.CommentsInfoItem
import org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.ContentNotSupportedException
import org.schabi.newpipe.extractor.exceptions.ExtractionException
import org.schabi.newpipe.extractor.exceptions.GeographicRestrictionException
import org.schabi.newpipe.extractor.exceptions.PaidContentException
import org.schabi.newpipe.extractor.exceptions.PrivateContentException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.kiosk.KioskInfo
import org.schabi.newpipe.extractor.linkhandler.ListLinkHandler
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem

/** One page of a list that is loaded while scrolling. */
class Chunk<T>(val items: List<T>, val next: Page?)

/** Suspending access to NewPipe Extractor. */
object Extraction {
    private const val STREAM_CACHE_SIZE = 30
    private const val STREAM_CACHE_MS = 60 * 60 * 1000L

    private class Cached(val info: StreamInfo, val time: Long)

    private val streams = object : LinkedHashMap<String, Cached>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, Cached>) = size > STREAM_CACHE_SIZE
    }

    fun init(language: String, country: String) {
        val locale = Locale.getDefault()
        NewPipe.init(
            DesktopDownloader,
            Localization.fromLocalizationCode(language).orElse(Localization(locale.language)),
            ContentCountry(country.ifEmpty { locale.country.ifEmpty { "US" } })
        )
        synchronized(streams) { streams.clear() }
    }

    val services: List<StreamingService> get() = NewPipe.getServices()

    fun service(id: Int): StreamingService = NewPipe.getService(id)

    private suspend fun <T> io(block: () -> T): T = runInterruptible(Dispatchers.IO, block)

    /** @param fresh whether the result must not come from the cache, because its URLs have expired */
    suspend fun stream(serviceId: Int, url: String, fresh: Boolean = false): StreamInfo {
        if (!fresh) {
            synchronized(streams) { streams[url] }
                ?.takeIf { System.currentTimeMillis() - it.time < STREAM_CACHE_MS }
                ?.let { return it.info }
        }
        val info = io { StreamInfo.getInfo(service(serviceId), url) }
        synchronized(streams) { streams[url] = Cached(info, System.currentTimeMillis()) }
        return info
    }

    private fun <T : InfoItem> InfoItemsPage<out T>.toChunk(): Chunk<T> =
        Chunk(items, nextPage.takeIf { hasNextPage() })

    suspend fun search(serviceId: Int, text: String, filter: String, page: Page?): Chunk<InfoItem> = io {
        val service = service(serviceId)
        val query = service.searchQHFactory
            .fromQuery(text, listOf(filter).filter { it.isNotEmpty() }, "")
        if (page != null) {
            SearchInfo.getMoreItems(service, query, page).toChunk()
        } else {
            val info = SearchInfo.getInfo(service, query)
            Chunk(info.relatedItems, info.nextPage.takeIf { info.hasNextPage() })
        }
    }

    fun searchFilters(serviceId: Int): List<String> =
        service(serviceId).searchQHFactory.availableContentFilter.toList()

    suspend fun suggestions(serviceId: Int, text: String): List<String> = try {
        io { service(serviceId).suggestionExtractor?.suggestionList(text).orEmpty() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        emptyList() // Not worth an error message
    }

    suspend fun kiosks(serviceId: Int): List<String> = io {
        val list = service(serviceId).kioskList
        val default = list.defaultKioskId
        listOfNotNull(default) + list.availableKiosks.filter { it != default }.sorted()
    }

    suspend fun kiosk(serviceId: Int, id: String, page: Page?): Chunk<InfoItem> = io {
        val service = service(serviceId)
        val url = service.kioskList.getListLinkHandlerFactoryByType(id).fromId(id).url
        if (page != null) {
            KioskInfo.getMoreItems(service, url, page).toChunk()
        } else {
            val info = KioskInfo.getInfo(service, url)
            Chunk(info.relatedItems, info.nextPage.takeIf { info.hasNextPage() })
        }
    }

    suspend fun channel(serviceId: Int, url: String): ChannelInfo =
        io { ChannelInfo.getInfo(service(serviceId), url) }

    suspend fun channelTab(serviceId: Int, tab: ListLinkHandler, page: Page?): Chunk<InfoItem> = io {
        val service = service(serviceId)
        if (page != null) {
            ChannelTabInfo.getMoreItems(service, tab, page).toChunk()
        } else {
            val info = ChannelTabInfo.getInfo(service, tab)
            Chunk(info.relatedItems, info.nextPage.takeIf { info.hasNextPage() })
        }
    }

    suspend fun playlist(serviceId: Int, url: String): PlaylistInfo =
        io { PlaylistInfo.getInfo(service(serviceId), url) }

    suspend fun playlistPage(serviceId: Int, url: String, page: Page): Chunk<InfoItem> =
        io { PlaylistInfo.getMoreItems(service(serviceId), url, page).toChunk() }

    /** @return null if the service or the video has no comments */
    suspend fun comments(serviceId: Int, url: String, page: Page?): Chunk<CommentsInfoItem>? = io {
        val service = service(serviceId)
        if (page != null) {
            CommentsInfo.getMoreItems(service, url, page).toChunk()
        } else {
            CommentsInfo.getInfo(service, url)?.takeUnless { it.isCommentsDisabled }
                ?.let { info -> Chunk(info.relatedItems, info.nextPage.takeIf { info.hasNextPage() }) }
        }
    }

    // region Feed

    private const val PARALLEL_UPDATES = 6
    private const val FEED_FRESH_MS = 5 * 60 * 1000L
    private val FEED_TABS = setOf(ChannelTabs.VIDEOS, ChannelTabs.LIVESTREAMS, ChannelTabs.TRACKS)

    /**
     * Looks for new videos in all subscribed channels.
     *
     * @param fast use the RSS feed if there is one, which lacks the duration but needs only a
     * single small request per channel
     * @return the channels that could not be loaded
     */
    suspend fun updateFeed(
        library: Library,
        fast: Boolean,
        onProgress: (done: Int, total: Int) -> Unit
    ): List<Subscription> = coroutineScope {
        val outdated = io {
            val updated = library.feedLastUpdated()
            library.subscriptions()
                .filter { System.currentTimeMillis() - (updated[it.uid] ?: 0) > FEED_FRESH_MS }
        }
        val semaphore = Semaphore(PARALLEL_UPDATES)
        var done = 0
        val lock = Any()
        onProgress(0, outdated.size)
        outdated.map { subscription ->
            async {
                semaphore.withPermit {
                    val failed = try {
                        val videos = newVideos(subscription, fast)
                        io { library.updateFeed(subscription, videos) }
                        null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        subscription
                    }
                    synchronized(lock) { onProgress(++done, outdated.size) }
                    failed
                }
            }
        }.awaitAll().filterNotNull()
    }

    private suspend fun newVideos(subscription: Subscription, fast: Boolean): List<Video> = io {
        val service = service(subscription.serviceId)
        val feed = if (fast) service.getFeedExtractor(subscription.url) else null
        if (feed != null) {
            feed.fetchPage()
            feed.initialPage.items.map { Video(it) }
        } else {
            val info = ChannelInfo.getInfo(service, subscription.url)
            info.tabs
                .filter { tab -> tab.contentFilters.any { it in FEED_TABS } }
                .flatMap { ChannelTabInfo.getInfo(service, it).relatedItems }
                .filterIsInstance<StreamInfoItem>()
                .map { item ->
                    // Some services leave out the channel in its own list
                    val video = Video(item)
                    video.copy(
                        uploader = video.uploader.ifEmpty { subscription.name },
                        uploaderUrl = video.uploaderUrl ?: subscription.url
                    )
                }
        }
    }

    // endregion
}

/** Whether another program could get what has failed here. */
fun Throwable.mayWorkElsewhere(): Boolean = when (this) {
    is IOException, // No connection
    is AgeRestrictedContentException,
    is GeographicRestrictionException,
    is PaidContentException,
    is PrivateContentException -> false

    else -> true
}

/** What to tell the user. */
fun Throwable.userMessage(): String = when (this) {
    is NothingPlayableException -> message!!
    is UnknownHostException -> "No internet connection"
    is SocketTimeoutException -> "The server did not answer in time"
    is ReCaptchaException -> "The service asks for a captcha. Please try again later."
    is AgeRestrictedContentException -> "This video is age-restricted and needs an account"
    is GeographicRestrictionException -> "This video is not available in your country"
    is PaidContentException -> "This video is only available to paying users"
    is PrivateContentException -> "This video is private"
    is ContentNotAvailableException -> message ?: "This content is not available"
    is ContentNotSupportedException -> "This content is not supported yet"
    is ExtractionException -> "The service has changed something that NewPipe does not understand yet"
    is IOException -> "Network error: ${message ?: javaClass.simpleName}"
    else -> message ?: javaClass.simpleName
}
