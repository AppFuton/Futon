package io.github.landwarderer.futon.backups.data.model

import io.github.landwarderer.futon.filter.data.PersistableFilter
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Consolidated single-JSON representation of all 11 backup sections for zero-knowledge
 * vault snapshot sync (UTF-8 JSON -> Zstd level 3 -> AES-256-GCM).
 */
@Serializable
data class VaultSnapshotDocument(
	@SerialName("schema_version") val schemaVersion: Int = 1,
	@SerialName("index") val index: BackupIndex = BackupIndex(),
	@SerialName("history") val history: List<HistoryBackup> = emptyList(),
	@SerialName("categories") val categories: List<CategoryBackup> = emptyList(),
	@SerialName("favourites") val favourites: List<FavouriteBackup> = emptyList(),
	@SerialName("settings") val settings: JsonObject = JsonObject(emptyMap()),
	@SerialName("reader_grid") val readerGrid: JsonObject = JsonObject(emptyMap()),
	@SerialName("bookmarks") val bookmarks: List<BookmarkBackup> = emptyList(),
	@SerialName("sources") val sources: List<SourceBackup> = emptyList(),
	@SerialName("scrobbling") val scrobbling: List<ScrobblingBackup> = emptyList(),
	@SerialName("statistics") val statistics: List<StatisticBackup> = emptyList(),
	@SerialName("saved_filters") val savedFilters: List<PersistableFilter> = emptyList(),
)
