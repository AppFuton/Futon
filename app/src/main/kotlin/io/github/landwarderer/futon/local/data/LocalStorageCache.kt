package io.github.landwarderer.futon.local.data

import android.content.Context
import android.graphics.Bitmap
import android.os.StatFs
import android.webkit.MimeTypeMap
import com.tomclaw.cache.DiskLruCache
import io.github.landwarderer.futon.core.exceptions.NoDataReceivedException
import io.github.landwarderer.futon.core.util.MimeTypes
import io.github.landwarderer.futon.core.util.ext.MimeType
import io.github.landwarderer.futon.core.util.ext.compressToPNG
import io.github.landwarderer.futon.core.util.ext.printStackTraceDebug
import io.github.landwarderer.futon.core.util.ext.subdir
import io.github.landwarderer.futon.core.util.ext.takeIfReadable
import io.github.landwarderer.futon.core.util.ext.takeIfWriteable
import io.github.landwarderer.futon.core.util.ext.writeAllCancellable
import org.koitharu.kotatsu.parsers.util.ifNullOrEmpty
import org.koitharu.kotatsu.parsers.util.md5
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import org.koitharu.kotatsu.parsers.util.suspendlazy.suspendLazy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.Source
import okio.buffer
import okio.sink
import okio.use
import java.io.File
import java.util.UUID

private const val JOURNAL_FILE_NAME = "journal.bin"

class LocalStorageCache(
	context: Context,
	private val dir: CacheDir,
	private val defaultSize: Long,
	private val minSize: Long,
) {

	private val appContext = context.applicationContext ?: context
	private val tmpPrefix = "tmp_${dir.dir}_"

	private val cacheDir = suspendLazy {
		val dirs = appContext.externalCacheDirs + appContext.cacheDir
		dirs.firstNotNullOf {
			it?.subdir(dir.dir)?.takeIfWriteable()
		}
	}
	private val lruCache = suspendLazy {
		val dir = cacheDir.get()
		val availableSize = (getAvailableSize() * 0.8).toLong()
		val size = defaultSize.coerceAtMost(availableSize).coerceAtLeast(minSize)
		runCatchingCancellable {
			DiskLruCache.create(dir, size).also { cache ->
				pruneOrphans(dir, cache, size)
			}
		}.recoverCatching { error ->
			error.printStackTraceDebug("LocalStorageCache::lruCache")
			dir.deleteRecursively()
			dir.mkdir()
			cleanBufferFiles(dir.parentFile)
			DiskLruCache.create(dir, size)
		}.getOrThrow()
	}

	suspend operator fun get(url: String): File? = withContext(Dispatchers.IO) {
		val cache = lruCache.get()
		cache.get(url)?.takeIfReadable()
	}

	suspend operator fun set(url: String, source: Source, mimeType: MimeType?): File = withContext(Dispatchers.IO) {
		val cache = lruCache.get()
		val file = createBufferFile(url, mimeType)
		try {
			val bytes = file.sink(append = false).buffer().use {
				it.writeAllCancellable(source)
			}
			if (bytes == 0L) {
				throw NoDataReceivedException(url)
			}
			cache.put(url, file)
		} finally {
			file.delete()
		}
	}

	suspend operator fun set(url: String, bitmap: Bitmap): File = withContext(Dispatchers.IO) {
		val cache = lruCache.get()
		val file = createBufferFile(url, MimeType("image/png"))
		try {
			bitmap.compressToPNG(file)
			cache.put(url, file)
		} finally {
			file.delete()
		}
	}

	suspend fun clear() = withContext(Dispatchers.IO) {
		val activeDir = cacheDir.get()
		lruCache.get().clearCache()
		val roots = appContext.externalCacheDirs + appContext.cacheDir
		for (root in roots) {
			val secondary = root?.let { File(it, dir.dir) } ?: continue
			if (secondary != activeDir && secondary.exists()) {
				secondary.deleteRecursively()
			}
		}
	}

	private suspend fun getAvailableSize(): Long = runCatchingCancellable {
		val dir = cacheDir.get()
		withContext(Dispatchers.IO) {
			dir.usableSpace.takeIf { it > 0L } ?: StatFs(dir.absolutePath).availableBytes
		}
	}.onFailure {
		it.printStackTraceDebug("LocalStorageCache::getAvailableSize")
	}.getOrDefault(defaultSize)

	private fun pruneOrphans(dir: File, cache: DiskLruCache, maxSize: Long) {
		val keys = cache.keySet()
		val validHashes = keys.mapTo(HashSet(keys.size)) { it.md5() }
		var actualBytes = 0L
		dir.listFiles()?.forEach { file ->
			when {
				file.name == JOURNAL_FILE_NAME -> Unit
				file.nameWithoutExtension !in validHashes -> file.delete()
				else -> actualBytes += file.length()
			}
		}
		if (actualBytes > maxSize) {
			cache.clearCache()
		}
		cleanBufferFiles(dir.parentFile)
	}

	private fun cleanBufferFiles(rootDir: File?) {
		rootDir?.listFiles()?.forEach { file ->
			if (file.isFile && file.name.startsWith(tmpPrefix)) {
				file.delete()
			}
		}
	}

	private suspend fun createBufferFile(url: String, mimeType: MimeType?): File {
		val ext = MimeTypes.getExtension(mimeType) ?: MimeTypeMap.getFileExtensionFromUrl(url).ifNullOrEmpty { "dat" }
		val cacheDir = cacheDir.get()
		val rootDir = checkNotNull(cacheDir.parentFile) { "Cannot get parent for ${cacheDir.absolutePath}" }
		val name = "$tmpPrefix${UUID.randomUUID()}.$ext"
		return File(rootDir, name)
	}
}
