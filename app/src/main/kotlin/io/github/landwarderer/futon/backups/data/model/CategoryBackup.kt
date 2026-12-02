package io.github.landwarderer.futon.backups.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import io.github.landwarderer.futon.favourites.data.FavouriteCategoryEntity
import io.github.landwarderer.futon.list.domain.ListSortOrder
import java.util.UUID

@Serializable
class CategoryBackup(
	@SerialName("category_id") val categoryId: Int,
	@SerialName("created_at") val createdAt: Long,
	@SerialName("sort_key") val sortKey: Int,
	@SerialName("title") val title: String,
	@SerialName("order") val order: String = ListSortOrder.NEWEST.name,
	@SerialName("track") val track: Boolean = true,
	@SerialName("show_in_lib") val isVisibleInLibrary: Boolean = true,
	@SerialName("updated_at") val updatedAt: Long = createdAt,
	@SerialName("sync_id") val syncId: String? = null,
) {

	constructor(entity: FavouriteCategoryEntity) : this(
		categoryId = entity.categoryId,
		createdAt = entity.createdAt,
		sortKey = entity.sortKey,
		title = entity.title,
		order = entity.order,
		track = entity.track,
		isVisibleInLibrary = entity.isVisibleInLibrary,
		updatedAt = entity.updatedAt,
		syncId = entity.syncId,
	)

	fun toEntity(
		localCategoryId: Int = categoryId,
		resolvedSyncId: String = syncId ?: UUID.randomUUID().toString(),
	) = FavouriteCategoryEntity(
		categoryId = localCategoryId,
		createdAt = createdAt,
		sortKey = sortKey,
		title = title,
		order = order,
		track = track,
		isVisibleInLibrary = isVisibleInLibrary,
		deletedAt = 0L,
		updatedAt = updatedAt,
		syncId = resolvedSyncId,
	)
}
