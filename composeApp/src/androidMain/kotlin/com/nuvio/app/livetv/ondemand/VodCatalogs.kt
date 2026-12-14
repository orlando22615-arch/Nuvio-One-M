package com.nuvio.app.livetv.ondemand

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalContext
import com.nuvio.app.features.catalog.CatalogPage
import com.nuvio.app.features.catalog.CatalogTarget
import com.nuvio.app.features.home.HomeCatalogSection
import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.livetv.LiveTv
import com.nuvio.app.livetv.model.LiveTvSettings
import com.nuvio.app.livetv.model.LiveUserState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Your provider's On Demand categories ("NL | NETFLIX", "NL | VIDEOLAND", "PT | NETFLIX" ...) as
 * Home rows and as catalogs in Search > Discover, like an add-on's catalogs.
 *
 * Which categories: the ones you see under Live TV > VOD, in your order and with your names
 * (Manage groups). Hidden and locked categories stay out. A title opens Nuvio's own page through
 * its TMDB id, where the provider's copy is one of the sources; titles without a TMDB id are
 * left out, because Nuvio can't open a page for them.
 */
object VodCatalogs {
    private const val ROW_SIZE = 20
    private const val KEY_PREFIX = "vod:"

    data class Catalog(val key: String, val type: String, val name: String, val category: VodCategory)

    private val _sections = MutableStateFlow<List<HomeCatalogSection>>(emptyList())
    /** Home rows, already filled (first page of each category). */
    val sections: StateFlow<List<HomeCatalogSection>> = _sections.asStateFlow()

    @Volatile private var catalogs: List<Catalog> = emptyList()
    @Volatile private var hidden: Set<String> = emptySet()
    @Volatile private var enabled: Boolean = true

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    /** Catalogs for Search > Discover. */
    fun discoverCatalogs(): List<Catalog> = if (enabled) catalogs else emptyList()

    fun isVodKey(key: String): Boolean = key.startsWith(KEY_PREFIX)

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    @Synchronized
    fun start(context: Context) {
        if (job != null) return
        val live = LiveTv.get(context.applicationContext)
        job = scope.launch {
            combine(live.onDemand.version, live.userState, live.prefs.settings) { v, user, settings -> Triple(v, user, settings) }
                .distinctUntilChanged()
                .debounce(1_000)
                .collect { (_, user, settings) -> rebuild(live.onDemand, user, settings) }
        }
    }

    private suspend fun rebuild(repo: OnDemandRepository, user: LiveUserState, settings: LiveTvSettings) {
        enabled = settings.vodCatalogsOnHome
        val locked = user.lockedGroups.filter { it.startsWith("vod:") }.map { it.removePrefix("vod:") }.toSet()
        val hide = user.vodHiddenCategories + locked
        hidden = hide
        val rank = user.vodGroupOrder.withIndex().associate { it.value to it.index }
        val list = VodKind.entries.flatMap { kind -> repo.categories(kind) }
            .filter { it.uid !in hide }
            .sortedWith(compareBy({ rank[it.uid] ?: Int.MAX_VALUE }, { if (it.kind == VodKind.MOVIE) 0 else 1 }))
            .map { c ->
                Catalog(KEY_PREFIX + c.uid, c.kind.contentType, user.vodGroupNames[c.uid] ?: c.name, c)
            }
        catalogs = list
        if (!settings.vodCatalogsOnHome) { _sections.value = emptyList(); return }
        _sections.value = list.mapNotNull { cat ->
            val page = page(repo, cat, 0, ROW_SIZE)
            if (page.items.isEmpty()) null else HomeCatalogSection(
                key = cat.key,
                title = cat.name,
                subtitle = "IPTV",
                addonName = "IPTV",
                target = CatalogTarget.Addon(manifestUrl = "", contentType = cat.type, catalogId = cat.key),
                items = page.items,
            )
        }
    }

    /** One page of a Discover catalog ([key] from [discoverCatalogs]). */
    suspend fun page(context: Context, key: String, skip: Int): CatalogPage {
        val cat = catalogs.firstOrNull { it.key == key } ?: return CatalogPage(emptyList(), 0, null)
        return page(LiveTv.get(context.applicationContext).onDemand, cat, skip, 60)
    }

    private suspend fun page(repo: OnDemandRepository, cat: Catalog, skip: Int, size: Int): CatalogPage {
        // read a bit more than asked: titles without a TMDB id are dropped
        val raw = repo.items(cat.category.kind, cat.category, hidden, false, size * 2, skip, VodSort.DEFAULT)
        val items = raw.mapNotNull { it.toMeta() }.distinctBy { it.id }.take(size)
        return CatalogPage(items = items, rawItemCount = raw.size, nextSkip = (skip + raw.size).takeIf { raw.size >= size * 2 })
    }

    private fun VodItem.toMeta(): MetaPreview? {
        val tmdb = tmdbId?.trim()?.takeIf { it.isNotEmpty() && it != "0" && it.all(Char::isDigit) } ?: return null
        return MetaPreview(
            id = "tmdb:$tmdb",
            type = kind.contentType,
            name = OnDemandDatabase.displayTitle(name),
            poster = icon,
            releaseInfo = year?.toString(),
        )
    }

    private val VodKind.contentType: String get() = if (this == VodKind.MOVIE) "movie" else "series"
}

/** The Home rows; starts filling them the first time Home shows. */
@Composable
fun rememberVodHomeSections(): List<HomeCatalogSection> {
    val context = LocalContext.current.applicationContext
    LaunchedEffect(Unit) { VodCatalogs.start(context) }
    return VodCatalogs.sections.collectAsState().value
}
