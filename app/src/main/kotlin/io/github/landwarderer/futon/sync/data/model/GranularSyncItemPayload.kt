package io.github.landwarderer.futon.sync.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import io.github.landwarderer.futon.backups.data.model.BookmarkBackup
import io.github.landwarderer.futon.backups.data.model.CategoryBackup
import io.github.landwarderer.futon.backups.data.model.FavouriteBackup
import io.github.landwarderer.futon.backups.data.model.HistoryBackup
import io.github.landwarderer.futon.backups.data.model.MangaBackup
import io.github.landwarderer.futon.backups.data.model.TagBackup
import io.github.landwarderer.futon.bookmarks.data.BookmarkEntity
import io.github.landwarderer.futon.core.db.entity.MangaWithTags
import io.github.landwarderer.futon.favourites.data.FavouriteCategoryEntity
import io.github.landwarderer.futon.favourites.data.FavouriteEntity
import io.github.landwarderer.futon.favourites.data.FavouriteManga
import io.github.landwarderer.futon.history.data.HistoryWithManga

/**
 * Granular encrypted record payloads stored in `/api/items`.
 * Each item is serialized to JSON and encrypted with AES-256-GCM using AAD = `item:<user_id>:<item_id>`.
 */
@Serializable
sealed interface GranularSyncItemPayload {

	@Serializable
	@SerialName("history")
	data class HistoryItem(
		@SerialName("history") val history: HistoryBackup,
		@SerialName("deleted_at") val deletedAt: Long = 0L,
	) : GranularSyncItemPayload {
		constructor(entity: HistoryWithManga) : this(
			history = HistoryBackup(entity),
			deletedAt = entity.history.deletedAt,
		)
	}

	@Serializable
	@SerialName("category")
	data class CategoryItem(
		@SerialName("category") val category: CategoryBackup,
		@SerialName("updated_at") val updatedAt: Long = category.updatedAt,
		@SerialName("deleted_at") val deletedAt: Long = 0L,
	) : GranularSyncItemPayload {
		constructor(entity: FavouriteCategoryEntity) : this(
			category = CategoryBackup(entity),
			updatedAt = entity.updatedAt,
			deletedAt = entity.deletedAt,
		)
	}

	@Serializable
	@SerialName("favourite")
	data class FavouriteItem(
		@SerialName("favourite") val favourite: FavouriteBackup,
		@SerialName("category_sync_id") val categorySyncId: String? = favourite.categorySyncId,
		@SerialName("deleted_at") val deletedAt: Long = 0L,
	) : GranularSyncItemPayload {
		constructor(entity: FavouriteManga) : this(
			favourite = FavouriteBackup(entity),
			categorySyncId = entity.categories
				.firstOrNull { it.categoryId.toLong() == entity.favourite.categoryId }?.syncId
				?: entity.categories.firstOrNull()?.syncId,
			deletedAt = entity.favourite.deletedAt,
		)
	}

	@Serializable
	@SerialName("bookmark")
	data class BookmarkItem(
		@SerialName("manga") val manga: MangaBackup,
		@SerialName("tags") val tags: Set<TagBackup>,
		@SerialName("bookmark") val bookmark: BookmarkBackup.Bookmark,
		@SerialName("deleted_at") val deletedAt: Long = 0L,
	) : GranularSyncItemPayload {
		constructor(manga: MangaWithTags, entity: BookmarkEntity) : this(
			manga = MangaBackup(manga.copy(tags = emptyList())),
			tags = manga.tags.mapTo(HashSet()) { TagBackup(it) },
			bookmark = BookmarkBackup.Bookmark(
				mangaId = entity.mangaId,
				pageId = entity.pageId,
				chapterId = entity.chapterId,
				page = entity.page,
				scroll = entity.scroll,
				imageUrl = entity.imageUrl,
				createdAt = entity.createdAt,
				percent = entity.percent,
			),
			deletedAt = 0L,
		)
	}

	@Serializable
	@SerialName("bookmark_tombstone")
	data class BookmarkTombstone(
		@SerialName("manga_id") val mangaId: Long,
		@SerialName("page_id") val pageId: Long,
		@SerialName("deleted_at") val deletedAt: Long,
	) : GranularSyncItemPayload

	companion object {
		fun historyId(mangaId: Long): String = "history:$mangaId"
		fun categoryId(syncId: String): String = "category:$syncId"
		fun favouriteId(mangaId: Long, categorySyncId: String): String = "favourite:$mangaId:$categorySyncId"
		fun bookmarkId(mangaId: Long, pageId: Long): String = "bookmark:$mangaId:$pageId"

		fun parseBookmarkId(itemId: String): Pair<Long, Long>? {
			val parts = itemId.split(':')
			if (parts.size != 3 || parts[0] != "bookmark") return null
			val mangaId = parts[1].toLongOrNull() ?: return null
			val pageId = parts[2].toLongOrNull() ?: return null
			return mangaId to pageId
		}
	}
}
