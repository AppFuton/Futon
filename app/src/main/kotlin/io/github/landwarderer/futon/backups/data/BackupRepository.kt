package io.github.landwarderer.futon.backups.data

import androidx.collection.ArrayMap
import androidx.room.withTransaction
import dagger.Reusable
import io.github.landwarderer.futon.backups.data.model.BackupIndex
import io.github.landwarderer.futon.backups.data.model.BookmarkBackup
import io.github.landwarderer.futon.backups.data.model.CategoryBackup
import io.github.landwarderer.futon.backups.data.model.FavouriteBackup
import io.github.landwarderer.futon.backups.data.model.HistoryBackup
import io.github.landwarderer.futon.backups.data.model.MangaBackup
import io.github.landwarderer.futon.backups.data.model.ScrobblingBackup
import io.github.landwarderer.futon.backups.data.model.SourceBackup
import io.github.landwarderer.futon.backups.data.model.StatisticBackup
import io.github.landwarderer.futon.backups.data.model.VaultSnapshotDocument
import io.github.landwarderer.futon.backups.domain.BackupSection
import io.github.landwarderer.futon.core.db.MangaDatabase
import io.github.landwarderer.futon.core.prefs.AppSettings
import io.github.landwarderer.futon.core.util.CompositeResult
import io.github.landwarderer.futon.core.util.progress.Progress
import io.github.landwarderer.futon.explore.data.MangaSourcesRepository
import io.github.landwarderer.futon.filter.data.PersistableFilter
import io.github.landwarderer.futon.filter.data.SavedFiltersRepository
import io.github.landwarderer.futon.reader.data.TapGridSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.collectIndexed
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.DecodeSequenceMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeToSequence
import kotlinx.serialization.json.encodeToStream
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.serializer
import org.json.JSONArray
import org.json.JSONObject
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.inject.Inject

@Reusable
class BackupRepository @Inject constructor(
    private val database: MangaDatabase,
    private val settings: AppSettings,
    private val tapGridSettings: TapGridSettings,
    private val mangaSourcesRepository: MangaSourcesRepository,
    private val savedFiltersRepository: SavedFiltersRepository,
) {

    private val json = Json {
        allowSpecialFloatingPointValues = true
        coerceInputValues = true
        encodeDefaults = true
        ignoreUnknownKeys = true
        useAlternativeNames = false
    }

    internal var transactionRunner: (suspend (suspend () -> Unit) -> Unit)? = null

    suspend fun createBackup(
        output: ZipOutputStream,
        progress: FlowCollector<Progress>?,
    ) {
        progress?.emit(Progress.INDETERMINATE)
        var commonProgress = Progress(0, BackupSection.entries.size)
        for (section in BackupSection.entries) {
            when (section) {
                BackupSection.INDEX -> output.writeJsonArray(
                    section = BackupSection.INDEX,
                    data = flowOf(BackupIndex()),
                    serializer = serializer(),
                )

                BackupSection.HISTORY -> output.writeJsonArray(
                    section = BackupSection.HISTORY,
                    data = database.getHistoryDao().dump().map { HistoryBackup(it) },
                    serializer = serializer(),
                )

                BackupSection.CATEGORIES -> output.writeJsonArray(
                    section = BackupSection.CATEGORIES,
                    data = database.getFavouriteCategoriesDao().findAll().asFlow().map { CategoryBackup(it) },
                    serializer = serializer(),
                )

                BackupSection.FAVOURITES -> output.writeJsonArray(
                    section = BackupSection.FAVOURITES,
                    data = database.getFavouritesDao().dump().map { FavouriteBackup(it) },
                    serializer = serializer(),
                )

                BackupSection.SETTINGS -> output.writeString(
                    section = BackupSection.SETTINGS,
                    data = dumpSettings(),
                )

                BackupSection.SETTINGS_READER_GRID -> output.writeString(
                    section = BackupSection.SETTINGS_READER_GRID,
                    data = dumpReaderGridSettings(),
                )

                BackupSection.BOOKMARKS -> output.writeJsonArray(
                    section = BackupSection.BOOKMARKS,
                    data = database.getBookmarksDao().dump().map { BookmarkBackup(it.first, it.second) },
                    serializer = serializer(),
                )

                BackupSection.SOURCES -> output.writeJsonArray(
                    section = BackupSection.SOURCES,
                    data = database.getSourcesDao().dumpEnabled().map { SourceBackup(it) },
                    serializer = serializer(),
                )

                BackupSection.SCROBBLING -> output.writeJsonArray(
                    section = BackupSection.SCROBBLING,
                    data = database.getScrobblingDao().dumpEnabled().map { ScrobblingBackup(it) },
                    serializer = serializer(),
                )

                BackupSection.STATS -> output.writeJsonArray(
                    section = BackupSection.STATS,
                    data = database.getStatsDao().dumpEnabled().map { StatisticBackup(it) },
                    serializer = serializer(),
                )

                BackupSection.SAVED_FILTERS -> {
                    val sources = mangaSourcesRepository.getEnabledSources()
                    val filters = sources.flatMap { source ->
                        savedFiltersRepository.getAll(source)
                    }
                    output.writeJsonArray(
                        section = BackupSection.SAVED_FILTERS,
                        data = filters.asFlow(),
                        serializer = serializer(),
                    )
                }
            }
            progress?.emit(commonProgress)
            commonProgress++
        }
        progress?.emit(commonProgress)
    }

    suspend fun restoreBackup(
        input: ZipInputStream,
        sections: Set<BackupSection>,
        progress: FlowCollector<Progress>?,
        isMerge: Boolean = false,
    ): CompositeResult {
        progress?.emit(Progress.INDETERMINATE)
        var commonProgress = Progress(0, sections.size)
        var entry = input.nextEntry
        var result = CompositeResult.EMPTY
        while (entry != null) {
            val section = BackupSection.of(entry)
            if (section in sections) {
                result += when (section) {
                    BackupSection.INDEX -> CompositeResult.EMPTY // useless in our case
                    BackupSection.HISTORY -> input.readJsonArray<HistoryBackup>(serializer()).restoreToDb {
                        upsertManga(it.manga)
                        getHistoryDao().upsert(it.toEntity())
                    }

                    BackupSection.CATEGORIES -> input.readJsonArray<CategoryBackup>(serializer()).restoreToDb {
                        getFavouriteCategoriesDao().upsert(it.toEntity())
                    }

                    BackupSection.FAVOURITES -> input.readJsonArray<FavouriteBackup>(serializer()).restoreToDb {
                        upsertManga(it.manga)
                        getFavouritesDao().upsert(it.toEntity())
                    }

                    BackupSection.SETTINGS -> input.readMap().let {
                        settings.upsertAll(it, isMerge)
                        CompositeResult.success()
                    }

                    BackupSection.SETTINGS_READER_GRID -> input.readMap().let {
                        tapGridSettings.upsertAll(it, isMerge)
                        CompositeResult.success()
                    }

                    BackupSection.BOOKMARKS -> input.readJsonArray<BookmarkBackup>(serializer()).restoreToDb {
                        upsertManga(it.manga)
                        getBookmarksDao().upsert(it.bookmarks.map { b -> b.toEntity() })
                    }

					BackupSection.SOURCES -> {
						val sources = input.readJsonArray<SourceBackup>(serializer()).toList()
						restoreSources(sources, isMerge)
					}

                    BackupSection.SCROBBLING -> input.readJsonArray<ScrobblingBackup>(serializer()).restoreToDb {
                        getScrobblingDao().upsert(it.toEntity())
                    }

                    BackupSection.STATS -> input.readJsonArray<StatisticBackup>(serializer()).restoreToDb {
                        getStatsDao().upsert(it.toEntity())
                    }

                    BackupSection.SAVED_FILTERS -> input.readJsonArray<PersistableFilter>(serializer())
                        .restoreWithoutTransaction {
                            savedFiltersRepository.save(it)
                        }

                    null -> CompositeResult.EMPTY // skip unknown entries
                }
                progress?.emit(commonProgress)
                commonProgress++
            }
            input.closeEntry()
            entry = input.nextEntry
        }
        progress?.emit(commonProgress)
        return result
    }

    private suspend fun <T> ZipOutputStream.writeJsonArray(
        section: BackupSection,
        data: Flow<T>,
        serializer: SerializationStrategy<T>,
    ) {
        data.onStart {
            putNextEntry(ZipEntry(section.entryName))
            write("[")
        }.onCompletion { error ->
            if (error == null) {
                write("]")
            }
            closeEntry()
            flush()
        }.collectIndexed { index, value ->
            if (index > 0) {
                write(",")
            }
            json.encodeToStream(serializer, value, this)
        }
    }

    private fun <T> InputStream.readJsonArray(
        serializer: DeserializationStrategy<T>,
    ): Sequence<T> = json.decodeToSequence(this, serializer, DecodeSequenceMode.ARRAY_WRAPPED)

	suspend fun exportVaultSnapshotBytes(): ByteArray {
		val sources = mangaSourcesRepository.getEnabledSources()
		val savedFilters = sources.flatMap { source ->
			savedFiltersRepository.getAll(source)
		}
		val doc = VaultSnapshotDocument(
			index = BackupIndex(),
			history = database.getHistoryDao().dump().map { HistoryBackup(it) }.toList(),
			categories = database.getFavouriteCategoriesDao().findAll().map { CategoryBackup(it) },
			favourites = database.getFavouritesDao().dump().map { FavouriteBackup(it) }.toList(),
			settings = json.parseToJsonElement(dumpSettings()).jsonObject,
			readerGrid = json.parseToJsonElement(dumpReaderGridSettings()).jsonObject,
			bookmarks = database.getBookmarksDao().dump().map { BookmarkBackup(it.first, it.second) }.toList(),
			sources = database.getSourcesDao().dumpEnabled().map { SourceBackup(it) }.toList(),
			scrobbling = database.getScrobblingDao().dumpEnabled().map { ScrobblingBackup(it) }.toList(),
			statistics = database.getStatsDao().dumpEnabled().map { StatisticBackup(it) }.toList(),
			savedFilters = savedFilters,
		)
		return json.encodeToString(VaultSnapshotDocument.serializer(), doc).toByteArray(Charsets.UTF_8)
	}

	suspend fun restoreVaultSnapshotBytes(
		jsonBytes: ByteArray,
		isMerge: Boolean = true,
		applySettings: Boolean = !isMerge,
	): CompositeResult {
		val doc = json.decodeFromString(
			VaultSnapshotDocument.serializer(),
			jsonBytes.toString(Charsets.UTF_8),
		)
		var result = CompositeResult.EMPTY
		val syncIdToLocalId = HashMap<String, Long>()
		val remoteCatIdToLocalId = HashMap<Int, Long>()
		if (!isMerge) {
			runInDbTransaction {
				database.getBookmarksDao().clear()
				database.getFavouritesDao().clear()
				database.getFavouriteCategoriesDao().clear()
				database.getHistoryDao().clearAll()
				database.getScrobblingDao().clear()
				database.getStatsDao().clear()
				database.getSourcesDao().disableAllSources()
				for (cat in doc.categories) {
					database.restoreCategoryItem(cat, syncIdToLocalId, remoteCatIdToLocalId)
					result += CompositeResult.success()
				}
				for (h in doc.history) {
					database.restoreHistoryItem(h)
					result += CompositeResult.success()
				}
				for (fav in doc.favourites) {
					database.restoreFavouriteItem(fav, syncIdToLocalId, remoteCatIdToLocalId)
					result += CompositeResult.success()
				}
				for (bm in doc.bookmarks) {
					database.upsertManga(bm.manga)
					database.getBookmarksDao().upsert(bm.bookmarks.map { it.toEntity() })
					result += CompositeResult.success()
				}
				for (src in doc.sources) {
					database.getSourcesDao().upsert(src.toEntity())
					result += CompositeResult.success()
				}
				for (scrobble in doc.scrobbling) {
					database.getScrobblingDao().upsert(scrobble.toEntity())
					result += CompositeResult.success()
				}
				for (stat in doc.statistics) {
					database.getStatsDao().upsert(stat.toEntity())
					result += CompositeResult.success()
				}
			}
			savedFiltersRepository.clearAll(mangaSourcesRepository.getEnabledSources() + mangaSourcesRepository.allMangaSources)
		} else {
			result += doc.categories.asSequence().restoreToDb { cat ->
				restoreCategoryItem(cat, syncIdToLocalId, remoteCatIdToLocalId)
			}
			result += doc.history.asSequence().restoreToDb { h ->
				restoreHistoryItem(h)
			}
			result += doc.favourites.asSequence().restoreToDb { fav ->
				restoreFavouriteItem(fav, syncIdToLocalId, remoteCatIdToLocalId)
			}
			result += doc.bookmarks.asSequence().restoreToDb {
				upsertManga(it.manga)
				getBookmarksDao().upsert(it.bookmarks.map { b -> b.toEntity() })
			}
			result += restoreSources(doc.sources, isMerge = true)
			result += doc.scrobbling.asSequence().restoreToDb {
				getScrobblingDao().upsert(it.toEntity())
			}
			result += doc.statistics.asSequence().restoreToDb {
				getStatsDao().upsert(it.toEntity())
			}
		}
		if (applySettings && doc.settings.isNotEmpty()) {
			settings.upsertAll(jsonObjectToMap(JSONObject(doc.settings.toString())), isMerge)
			result += CompositeResult.success()
		}
		if (applySettings && doc.readerGrid.isNotEmpty()) {
			tapGridSettings.upsertAll(jsonObjectToMap(JSONObject(doc.readerGrid.toString())), isMerge)
			result += CompositeResult.success()
		}
		result += doc.savedFilters.asSequence().restoreWithoutTransaction {
			savedFiltersRepository.save(it)
		}
		return result
	}

	private suspend fun MangaDatabase.restoreCategoryItem(
		cat: CategoryBackup,
		syncIdToLocalId: MutableMap<String, Long>,
		remoteCatIdToLocalId: MutableMap<Int, Long>,
	) {
		val dao = getFavouriteCategoriesDao()
		val syncId = cat.syncId
		val existing = if (syncId != null) {
			dao.findBySyncIdIncludingDeleted(syncId)
		} else {
			dao.findIncludingDeleted(cat.categoryId)
		}
		if (existing == null) {
			val resolvedSyncId = syncId ?: java.util.UUID.randomUUID().toString()
			val entity = cat.toEntity(
				localCategoryId = if (syncId != null) 0 else cat.categoryId,
				resolvedSyncId = resolvedSyncId,
			)
			val newId = if (entity.categoryId == 0) {
				dao.insert(entity)
			} else {
				dao.upsert(entity)
				entity.categoryId.toLong()
			}
			syncIdToLocalId[resolvedSyncId] = newId
			remoteCatIdToLocalId[cat.categoryId] = newId
		} else {
			val localId = existing.categoryId.toLong()
			syncIdToLocalId[existing.syncId] = localId
			remoteCatIdToLocalId[cat.categoryId] = localId
			if (maxOf(existing.updatedAt, existing.deletedAt) < cat.updatedAt) {
				dao.upsert(cat.toEntity(localCategoryId = existing.categoryId, resolvedSyncId = existing.syncId))
			}
		}
	}

	private suspend fun MangaDatabase.restoreHistoryItem(h: HistoryBackup) {
		val dao = getHistoryDao()
		val existing = dao.findIncludingDeleted(h.mangaId)
		if (existing == null || maxOf(existing.updatedAt, existing.deletedAt) < h.updatedAt) {
			upsertManga(h.manga)
			dao.upsert(h.toEntity())
		}
	}

	private suspend fun MangaDatabase.restoreFavouriteItem(
		fav: FavouriteBackup,
		syncIdToLocalId: Map<String, Long>,
		remoteCatIdToLocalId: Map<Int, Long>,
	) {
		val localCategoryId = fav.categorySyncId?.let { syncIdToLocalId[it] }
			?: remoteCatIdToLocalId[fav.categoryId.toInt()]
			?: fav.categoryId
		val category = getFavouriteCategoriesDao().findIncludingDeleted(localCategoryId.toInt())
		if (category != null && (category.deletedAt == 0L || category.deletedAt < fav.createdAt)) {
			val favDao = getFavouritesDao()
			val existing = favDao.findIncludingDeleted(fav.mangaId, localCategoryId)
			if (existing == null || maxOf(existing.createdAt, existing.deletedAt) < fav.createdAt) {
				upsertManga(fav.manga)
				favDao.upsert(fav.toEntity(localCategoryId = localCategoryId))
			}
		}
	}

	private suspend fun restoreSources(
		sources: List<SourceBackup>,
		isMerge: Boolean,
	): CompositeResult {
		if (!isMerge && sources.isNotEmpty()) {
			database.getSourcesDao().disableAllSources()
		}
		return sources.asSequence().restoreToDb {
			getSourcesDao().upsert(it.toEntity())
		}
	}

	private fun InputStream.readMap(): Map<String, Any?> {
		val jo = JSONArray(readString()).getJSONObject(0)
		return jsonObjectToMap(jo)
	}

	private fun jsonObjectToMap(jo: JSONObject): Map<String, Any?> {
		val map = ArrayMap<String, Any?>(jo.length())
		val keys = jo.keys()
		while (keys.hasNext()) {
			val key = keys.next()
			map[key] = jo.get(key)
		}
		return map
	}

    private fun ZipOutputStream.writeString(
        section: BackupSection,
        data: String,
    ) {
        putNextEntry(ZipEntry(section.entryName))
        try {
            write("[")
            write(data)
            write("]")
        } finally {
            closeEntry()
            flush()
        }
    }

    private fun OutputStream.write(str: String) = write(str.toByteArray())

    private fun InputStream.readString(): String = readBytes().decodeToString()

    private fun dumpSettings(): String {
        val map = settings.getAllValues().toMutableMap()
        map.remove(AppSettings.KEY_APP_PASSWORD)
        map.remove(AppSettings.KEY_PROXY_PASSWORD)
        map.remove(AppSettings.KEY_PROXY_LOGIN)
        map.remove(AppSettings.KEY_INCOGNITO_MODE)
        return JSONObject(map).toString()
    }

    private fun dumpReaderGridSettings(): String {
        return JSONObject(tapGridSettings.getAllValues()).toString()
    }

    private suspend fun MangaDatabase.upsertManga(manga: MangaBackup) {
        val tags = manga.tags.map { it.toEntity() }
        getTagsDao().upsert(tags)
        getMangaDao().upsert(manga.toEntity(), tags)
    }

    private suspend inline fun <T> Sequence<T>.restoreToDb(crossinline block: suspend MangaDatabase.(T) -> Unit): CompositeResult {
        return fold(CompositeResult.EMPTY) { result, item ->
            result + runCatchingCancellable {
                runInDbTransaction {
                    database.block(item)
                }
            }
        }
    }

    private suspend fun runInDbTransaction(block: suspend () -> Unit) {
        val customRunner = transactionRunner
        if (customRunner != null) {
            customRunner(block)
        } else {
            database.withTransaction { block() }
        }
    }

    private suspend inline fun <T> Sequence<T>.restoreWithoutTransaction(crossinline block: suspend (T) -> Unit): CompositeResult {
        return fold(CompositeResult.EMPTY) { result, item ->
            result + runCatchingCancellable {
                block(item)
            }
        }
    }
}
