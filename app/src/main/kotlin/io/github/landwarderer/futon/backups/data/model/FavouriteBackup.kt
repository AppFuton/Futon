package io.github.landwarderer.futon.backups.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import io.github.landwarderer.futon.core.db.entity.MangaWithTags
import io.github.landwarderer.futon.favourites.data.FavouriteEntity
import io.github.landwarderer.futon.favourites.data.FavouriteManga

@Serializable
class FavouriteBackup(
	@SerialName("manga_id") val mangaId: Long,
	@SerialName("category_id") val categoryId: Long,
	@SerialName("sort_key") val sortKey: Int = 0,
	@SerialName("pinned") val isPinned: Boolean = false,
	@SerialName("created_at") val createdAt: Long,
	@SerialName("manga") val manga: MangaBackup,
	@SerialName("category_sync_id") val categorySyncId: String? = null,
) {

	constructor(entity: FavouriteManga) : this(
		mangaId = entity.manga.id,
		categoryId = entity.favourite.categoryId,
		sortKey = entity.favourite.sortKey,
		isPinned = entity.favourite.isPinned,
		createdAt = entity.favourite.createdAt,
		manga = MangaBackup(MangaWithTags(entity.manga, entity.tags)),
		categorySyncId = entity.categories.firstOrNull { it.categoryId.toLong() == entity.favourite.categoryId }?.syncId
			?: entity.categories.firstOrNull()?.syncId,
	)

	fun toEntity(localCategoryId: Long = categoryId) = FavouriteEntity(
		mangaId = mangaId,
		categoryId = localCategoryId,
		sortKey = sortKey,
		isPinned = isPinned,
		createdAt = createdAt,
		deletedAt = 0L,
	)
}
