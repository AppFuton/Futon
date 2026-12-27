package io.github.landwarderer.futon.local.data

import android.content.Context
import io.github.landwarderer.futon.core.util.MimeTypes
import kotlinx.coroutines.test.runTest
import okio.Buffer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.io.File

class LocalStorageCacheTest {

	@get:Rule
	val tempFolder = TemporaryFolder()

	@Test
	fun startupPrunesOrphansAndClearLeavesActiveBuffersAlone() = runTest {
		val context = mock(Context::class.java)
		val primaryRoot = tempFolder.newFolder("external_cache")
		val secondaryRoot = tempFolder.newFolder("internal_cache")
		val pagesDir = File(primaryRoot, CacheDir.PAGES.dir).apply { mkdirs() }
		val secondaryPages = File(secondaryRoot, CacheDir.PAGES.dir).apply { mkdirs() }
		val staleSecondaryFile = File(secondaryPages, "old.jpg").apply { writeText("stale") }
		val orphanInPages = File(pagesDir, "deadbeef.png").apply { writeText("untracked") }
		val orphanBuffer = File(primaryRoot, "tmp_pages_orphan.dat").apply { writeText("partial") }
		val otherCacheBuffer = File(primaryRoot, "tmp_favicons_active.dat").apply { writeText("keep") }
		`when`(context.externalCacheDirs).thenReturn(arrayOf(primaryRoot))
		`when`(context.cacheDir).thenReturn(secondaryRoot)

		val storageCache = LocalStorageCache(
			context = context,
			dir = CacheDir.PAGES,
			defaultSize = 1024L * 1024L,
			minSize = 1024L,
		)

		val source = Buffer().writeUtf8("page-bytes")
		val stored = storageCache.set("https://example.org/1.jxl", source, MimeTypes.JXL)
		assertTrue(stored.exists())
		assertFalse(orphanInPages.exists())
		assertFalse(orphanBuffer.exists())
		assertTrue(otherCacheBuffer.exists())
		assertNotNull(storageCache["https://example.org/1.jxl"])

		val activeBuffer = File(primaryRoot, "tmp_pages_inflight.dat").apply {
			writeText("downloading")
		}
		storageCache.clear()

		assertNull(storageCache["https://example.org/1.jxl"])
		assertFalse(staleSecondaryFile.exists())
		assertTrue(activeBuffer.exists())
		assertTrue(otherCacheBuffer.exists())
	}

	@Test
	fun startupResetsCacheWhenOnDiskBytesExceedMaxSize() = runTest {
		val context = mock(Context::class.java)
		val cacheRoot = tempFolder.newFolder("oversized_cache")
		`when`(context.externalCacheDirs).thenReturn(emptyArray())
		`when`(context.cacheDir).thenReturn(cacheRoot)

		val first = LocalStorageCache(
			context = context,
			dir = CacheDir.PAGES,
			defaultSize = 64L,
			minSize = 64L,
		)
		val stored = first.set("https://example.org/page.jxl", Buffer().writeUtf8("small"), MimeTypes.JXL)
		assertTrue(stored.exists())

		// Simulate out-of-band bloat past maxSize (e.g. legacy in-place PNG overwrite).
		stored.writeBytes(ByteArray(256) { 1 })

		val reopened = LocalStorageCache(
			context = context,
			dir = CacheDir.PAGES,
			defaultSize = 64L,
			minSize = 64L,
		)
		assertNull(reopened["https://example.org/page.jxl"])
		assertFalse(stored.exists())
	}
}
