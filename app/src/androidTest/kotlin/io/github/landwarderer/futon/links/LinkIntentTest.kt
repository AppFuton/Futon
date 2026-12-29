package io.github.landwarderer.futon.links

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LinkIntentTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val pm = context.packageManager
    private val base = "io.github.landwarderer.futon"
    private val id = "01234567-89ab-cdef-1234-56789abcdef0"

    @Suppress("DEPRECATION")
    private fun handlers(intent: Intent, disabled: Boolean = false) = pm.queryIntentActivities(
        intent.setPackage(context.packageName),
        PackageManager.MATCH_DEFAULT_ONLY or (if (disabled) PackageManager.MATCH_DISABLED_COMPONENTS else 0),
    ).map { it.activityInfo.name }

    private val aliases by lazy {
        context.assets.open("link-domains.tsv").bufferedReader().useLines { lines ->
            lines.filterNot { it.endsWith('\t') }.associate { line ->
                line.substringBefore('\t') to "$base.links.${line.substringAfterLast('\t')}"
            }
        }
    }

    private fun view(path: String) = Intent(Intent.ACTION_VIEW, Uri.parse("https://$path"))
        .addCategory(Intent.CATEGORY_BROWSABLE)

    @Test
    fun filtersAndShareTarget() {
        assertEquals(listOf(aliases.getValue("mangadex.org")), handlers(view("www.mangadex.org/title/$id/slug"), true))
        assertEquals(listOf(aliases.getValue("mangadex.org")), handlers(view("mangadex.org/chapter/$id/4"), true))
        assertTrue(handlers(view("mangadex.org/author/$id"), true).isEmpty())
        assertTrue(handlers(view("mangadex.org.example.com/title/$id"), true).isEmpty())
        assertTrue("$base.details.ui.DetailsActivity" in handlers(view("futon.app/manga?id=1"), true))
        assertTrue("$base.links.ShareLinkActivity" in handlers(Intent(Intent.ACTION_SEND).setType("text/plain")))
    }

    @Test
    fun webtoonsOnlyClaimsSeriesAndEpisodePaths() {
        for (host in listOf("www.webtoons.com", "m.webtoons.com", "webtoons.com")) {
            for (path in listOf("en/drama/a/list", "fr/drama/a/ep-1/viewer", "zh-hant/drama/a/viewer/")) {
                assertEquals(listOf(aliases.getValue(host)), handlers(view("$host/$path?title_no=12"), true))
            }
            for (path in listOf("", "en/", "en/search", "en/drama/a/other", "xx/drama/a/list")) {
                assertTrue(handlers(view("$host/$path"), true).isEmpty())
            }
        }
        assertTrue(handlers(view("webtoons.com.example.org/en/drama/a/list?title_no=1"), true).isEmpty())
    }

    @Test
    fun sharingOnlySitesHaveNoBrowserFilterEvenWhenIncludingDisabledComponents() {
        assertTrue(handlers(view("comick.live/comic/example"), true).isEmpty())
        assertTrue(handlers(view("mangaplus.shueisha.co.jp/titles/100001"), true).isEmpty())
    }

    @Test
    fun independentAliases() {
        for (path in listOf(
            "mangadex.org/title/$id",
            "www.webtoons.com/en/drama/a/list?title_no=1",
        )) {
            val name = aliases.getValue(path.substringBefore('/'))
            val component = ComponentName(context, name)
            val previous = pm.getComponentEnabledSetting(component)
            try {
                pm.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
                assertTrue(name in handlers(view(path)))
                pm.setComponentEnabledSetting(component, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
                assertFalse(name in handlers(view(path)))
            } finally {
                pm.setComponentEnabledSetting(component, previous, PackageManager.DONT_KILL_APP)
            }
        }
    }
}
