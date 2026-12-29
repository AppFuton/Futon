package io.github.landwarderer.futon.links

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import io.github.landwarderer.futon.R
import io.github.landwarderer.futon.core.nav.ReaderIntent
import io.github.landwarderer.futon.core.nav.router
import io.github.landwarderer.futon.core.parser.MangaLinkResolver
import io.github.landwarderer.futon.core.util.ext.printStackTraceDebug
import io.github.landwarderer.futon.reader.ui.ReaderState
import javax.inject.Inject

@AndroidEntryPoint
class LinkActivity : FragmentActivity() {
    @Inject lateinit var resolver: MangaLinkResolver

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(FrameLayout(this).apply {
            addView(ProgressBar(context), FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        })
        lifecycleScope.launch(Dispatchers.Main.immediate) {
            val result = runCatchingCancellable {
                withContext(Dispatchers.IO) {
                    when (intent.action) {
                        Intent.ACTION_VIEW -> resolver.incoming(listOfNotNull(intent.dataString).asSequence())
                        Intent.ACTION_SEND -> resolver.shared(
                            intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty(),
                        )
                        else -> null
                    }
                }
            }.onFailure { it.printStackTraceDebug() }.getOrNull()
            if (isFinishing) return@launch
            if (result == null) {
                Toast.makeText(this@LinkActivity, R.string.link_unavailable, Toast.LENGTH_LONG).show()
            } else if (result.chapter == null) {
                router.openDetails(result.manga)
            } else {
                router.openReader(
                    ReaderIntent.Builder(this@LinkActivity)
                        .manga(result.manga)
                        .branch(result.chapter.branch)
                        .state(ReaderState(result.chapter.id, result.page, 0))
                        .build(),
                )
            }
            finish()
        }
    }
}
