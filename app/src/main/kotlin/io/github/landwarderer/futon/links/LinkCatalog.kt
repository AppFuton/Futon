package io.github.landwarderer.futon.links

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.koitharu.kotatsu.parsers.model.ParserMangaSource
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import io.github.landwarderer.futon.core.model.isNsfw
import io.github.landwarderer.futon.core.prefs.AppSettings
import io.github.landwarderer.futon.core.util.ext.printStackTraceDebug
import io.github.landwarderer.futon.explore.data.MangaSourcesRepository
import javax.inject.Inject
import javax.inject.Singleton

data class LinkSource(
    val host: String,
    val source: ParserMangaSource,
    val group: String,
    val enabled: Boolean,
    val browserEligible: Boolean,
    val alias: String,
) {
    internal fun withSettings(enabledNames: Set<String>, handleLinks: Boolean, onlyEnabled: Boolean): LinkSource {
        val selected = source.name in enabledNames
        return copy(
            enabled = selected,
            browserEligible = alias.isNotEmpty() && handleLinks && (selected || !onlyEnabled),
        )
    }

    fun matches(domain: String) = host.removePrefix("www.") == domain.removePrefix("www.")
}

internal fun List<LinkSource>.activeBrowserAliases(): Set<String> = asSequence()
    .filter { it.browserEligible }
    .mapTo(HashSet()) { it.alias }

@Singleton
class LinkCatalog @Inject constructor(
    @ApplicationContext private val context: Context,
    private val sources: MangaSourcesRepository,
    private val settings: AppSettings,
) {
    internal val inventory: List<LinkSource> by lazy {
        val parsers = sources.allMangaSources.associateBy { it.name }
        context.assets.open("link-domains.tsv").bufferedReader().useLines { lines ->
            lines.mapNotNull { line ->
                val (host, name, group, alias) = line.split('\t')
                val source = parsers[name] ?: return@mapNotNull null
                LinkSource(host, source, group, enabled = false, browserEligible = false, alias = alias)
            }.toList()
        }
    }

    private fun snapshot(names: Set<String>): List<LinkSource> {
        val hidden = settings.isNsfwContentDisabled
        val master = settings.handleLinks
        val onlyEnabled = settings.linksEnabledOnly
        return inventory.mapNotNull {
            if (hidden && it.source.isNsfw()) return@mapNotNull null
            it.withSettings(names, master, onlyEnabled)
        }
    }

    fun isUnique(host: String) = inventory.asSequence()
        .filter { it.matches(host) }
        .map { it.source.name }.distinct().take(2).count() == 1

    suspend fun current() = snapshot(sources.getEnabledSources().mapTo(HashSet()) { it.name })

    fun observe() = combine(
        sources.observeEnabledSources(),
        settings.observe(AppSettings.KEY_HANDLE_LINKS, AppSettings.KEY_LINKS_ENABLED_ONLY, AppSettings.KEY_DISABLE_NSFW),
    ) { enabled, _ -> snapshot(enabled.mapTo(HashSet()) { it.name }) }

    suspend fun synchronize() {
        val aliases = inventory.map { it.alias }.filter { it.isNotEmpty() }.distinct()
        observe().map { it.activeBrowserAliases() }.distinctUntilChanged().collect { active ->
            val states = aliases.associate { "io.github.landwarderer.futon.links.$it" to (it in active) }
            runCatchingCancellable { applyStates(states) }.onFailure { it.printStackTraceDebug() }
        }
    }

    private fun applyStates(states: Map<String, Boolean>) {
        val pm = context.packageManager
        val changes = states.mapNotNull { (name, enabled) ->
            val component = ComponentName(context, name)
            val current = pm.getComponentEnabledSetting(component)
            val desired = if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            if (current == desired) null else component to desired
        }
        if (changes.isEmpty()) return
        if (Build.VERSION.SDK_INT >= 33) {
            pm.setComponentEnabledSettings(changes.map { (component, state) ->
                PackageManager.ComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
            })
        } else {
            for ((component, state) in changes) {
                pm.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
            }
        }
    }

    companion object {
        private const val LEGACY_BROWSER = "io.github.landwarderer.futon.details.ui.DetailsByLinkActivity"

        fun wasEnabled(context: Context) = context.packageManager.getComponentEnabledSetting(
            ComponentName(context, LEGACY_BROWSER),
        ) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    }
}
