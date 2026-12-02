package io.github.landwarderer.futon.favourites.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RoomWarnings
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
abstract class FavouriteCategoriesDao {

	@Query("SELECT * FROM favourite_categories WHERE category_id = :id AND deleted_at = 0")
	abstract suspend fun find(id: Int): FavouriteCategoryEntity

	@Query("SELECT * FROM favourite_categories WHERE deleted_at = 0 ORDER BY sort_key")
	abstract suspend fun findAll(): List<FavouriteCategoryEntity>

	@Query("SELECT * FROM favourite_categories ORDER BY sort_key")
	abstract suspend fun findAllIncludingDeleted(): List<FavouriteCategoryEntity>

	@Query("SELECT * FROM favourite_categories WHERE category_id = :id")
	abstract suspend fun findIncludingDeleted(id: Int): FavouriteCategoryEntity?

	@Query("SELECT * FROM favourite_categories WHERE sync_id = :syncId LIMIT 1")
	abstract suspend fun findBySyncIdIncludingDeleted(syncId: String): FavouriteCategoryEntity?

	@Query("SELECT * FROM favourite_categories WHERE deleted_at = 0 ORDER BY sort_key")
	abstract fun observeAll(): Flow<List<FavouriteCategoryEntity>>

	@Query("SELECT * FROM favourite_categories WHERE deleted_at = 0 AND show_in_lib = 1 ORDER BY sort_key")
	abstract fun observeAllVisible(): Flow<List<FavouriteCategoryEntity>>

	@Query("SELECT * FROM favourite_categories WHERE category_id = :id AND deleted_at = 0")
	abstract fun observe(id: Long): Flow<FavouriteCategoryEntity?>

	@Insert(onConflict = OnConflictStrategy.ABORT)
	abstract suspend fun insert(category: FavouriteCategoryEntity): Long

	suspend fun delete(id: Long) {
		val now = System.currentTimeMillis()
		setDeletedAt(id, now, now)
	}

	suspend fun markDeleted(id: Long, deletedAt: Long) = setDeletedAt(id, deletedAt, deletedAt)

	suspend fun update(id: Long, title: String, order: String, tracker: Boolean, onShelf: Boolean) =
		updateImpl(id, title, order, tracker, onShelf, System.currentTimeMillis())

	suspend fun updateOrder(id: Long, order: String) =
		updateOrderImpl(id, order, System.currentTimeMillis())

	suspend fun updateTracking(id: Long, isEnabled: Boolean) =
		updateTrackingImpl(id, isEnabled, System.currentTimeMillis())

	suspend fun updateVisibility(id: Long, isEnabled: Boolean) =
		updateVisibilityImpl(id, isEnabled, System.currentTimeMillis())

	suspend fun updateSortKey(id: Long, sortKey: Int) =
		updateSortKeyImpl(id, sortKey, System.currentTimeMillis())

	@Query("UPDATE favourite_categories SET title = :title, `order` = :order, `track` = :tracker, `show_in_lib` = :onShelf, updated_at = :updatedAt WHERE category_id = :id")
	protected abstract suspend fun updateImpl(id: Long, title: String, order: String, tracker: Boolean, onShelf: Boolean, updatedAt: Long)

	@Query("UPDATE favourite_categories SET `order` = :order, updated_at = :updatedAt WHERE category_id = :id")
	protected abstract suspend fun updateOrderImpl(id: Long, order: String, updatedAt: Long)

	@Query("UPDATE favourite_categories SET `track` = :isEnabled, updated_at = :updatedAt WHERE category_id = :id")
	protected abstract suspend fun updateTrackingImpl(id: Long, isEnabled: Boolean, updatedAt: Long)

	@Query("UPDATE favourite_categories SET `show_in_lib` = :isEnabled, updated_at = :updatedAt WHERE category_id = :id")
	protected abstract suspend fun updateVisibilityImpl(id: Long, isEnabled: Boolean, updatedAt: Long)

	@Query("UPDATE favourite_categories SET sort_key = :sortKey, updated_at = :updatedAt WHERE category_id = :id")
	protected abstract suspend fun updateSortKeyImpl(id: Long, sortKey: Int, updatedAt: Long)

	@Query("DELETE FROM favourite_categories")
	abstract suspend fun clear()

	@Query("DELETE FROM favourite_categories WHERE deleted_at != 0 AND deleted_at < :maxDeletionTime")
	abstract suspend fun gc(maxDeletionTime: Long)

	@Query("SELECT MAX(sort_key) FROM favourite_categories WHERE deleted_at = 0")
	protected abstract suspend fun getMaxSortKey(): Int?

	@SuppressWarnings(RoomWarnings.QUERY_MISMATCH) // for the new_chapters column
	@Query("SELECT favourite_categories.*, (SELECT SUM(chapters_new) FROM tracks WHERE tracks.manga_id IN (SELECT manga_id FROM favourites WHERE favourites.category_id = favourite_categories.category_id)) AS new_chapters FROM favourite_categories WHERE track = 1 AND show_in_lib = 1 AND deleted_at = 0 AND new_chapters > 0 ORDER BY new_chapters DESC LIMIT :limit")
	abstract suspend fun getMostUpdatedCategories(limit: Int): List<FavouriteCategoryEntity>

	suspend fun getNextSortKey(): Int {
		return (getMaxSortKey() ?: 0) + 1
	}

	@Upsert
	abstract suspend fun upsert(entity: FavouriteCategoryEntity)

	@Query("UPDATE favourite_categories SET deleted_at = :deletedAt, updated_at = :updatedAt WHERE category_id = :id")
	protected abstract suspend fun setDeletedAt(id: Long, deletedAt: Long, updatedAt: Long)
}
