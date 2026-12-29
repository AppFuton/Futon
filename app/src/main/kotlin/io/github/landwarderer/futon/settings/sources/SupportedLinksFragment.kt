package io.github.landwarderer.futon.settings.sources

import android.content.pm.verify.domain.DomainVerificationManager
import android.content.pm.verify.domain.DomainVerificationUserState
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import androidx.appcompat.widget.SearchView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import io.github.landwarderer.futon.R
import io.github.landwarderer.futon.databinding.FragmentSupportedLinksBinding
import io.github.landwarderer.futon.links.LinkCatalog
import io.github.landwarderer.futon.links.LinkSource
import io.github.landwarderer.futon.links.activeBrowserAliases
import io.github.landwarderer.futon.links.openSupportedLinksSettings
import io.github.landwarderer.futon.settings.SettingsActivity
import javax.inject.Inject

@AndroidEntryPoint
class SupportedLinksFragment : Fragment(R.layout.fragment_supported_links) {
    @Inject lateinit var catalog: LinkCatalog

    override fun onResume() {
        super.onResume()
        (activity as? SettingsActivity)?.setSectionTitle(getString(R.string.manage_supported_links))
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val binding = FragmentSupportedLinksBinding.bind(view)
        val context = view.context
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            v.updatePadding(bottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom)
            insets
        }
        binding.openSettings.setOnClickListener { context.openSupportedLinksSettings() }
        val adapter = ArrayAdapter<String>(context, android.R.layout.simple_list_item_1)
        binding.domains.adapter = adapter
        var rows = emptyList<Pair<LinkSource, Int>>()
        fun refresh() {
            val query = binding.search.query.toString().trim()
            val visible = rows.filter { (link, _) ->
                (link.enabled || binding.showDisabled.isChecked) &&
                    (link.source.title.contains(query, true) || link.host.contains(query, true))
            }.map { (link, status) ->
                "${link.source.title} · ${getString(status)}\n${link.host}"
            }
            adapter.setNotifyOnChange(false)
            adapter.clear()
            adapter.addAll(visible)
            adapter.notifyDataSetChanged()
        }
        binding.showDisabled.setOnCheckedChangeListener { _, _ -> refresh() }
        binding.search.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?) = false
            override fun onQueryTextChange(newText: String?): Boolean {
                refresh()
                return true
            }
        })
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main.immediate) {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                catalog.observe().map { links ->
                    val approvals = if (Build.VERSION.SDK_INT >= 31) {
                        runCatchingCancellable {
                            val state = context.getSystemService(DomainVerificationManager::class.java)
                                ?.getDomainVerificationUserState(context.packageName)
                            state?.hostToStateMap?.mapValues { (_, value) ->
                                when {
                                    !state.isLinkHandlingAllowed -> R.string.links_system_disabled
                                    value == DomainVerificationUserState.DOMAIN_STATE_NONE -> R.string.links_approval_needed
                                    else -> R.string.links_approved
                                }
                            }
                        }.getOrNull()
                    } else null
                    val active = links.activeBrowserAliases()
                    links.sortedWith(compareBy({ it.alias !in active }, { it.source.title }, { it.host })).map {
                        it to when {
                            it.alias !in active -> R.string.links_share_only
                            else -> approvals?.get(it.host) ?: R.string.links_unavailable
                        }
                    }
                }.flowOn(Dispatchers.IO).collect {
                    rows = it
                    refresh()
                }
            }
        }
    }
}
