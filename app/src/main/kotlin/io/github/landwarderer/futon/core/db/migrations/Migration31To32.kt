package io.github.landwarderer.futon.core.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.landwarderer.futon.favourites.data.FavouriteCategoryEntity

class Migration31To32 : Migration(31, 32) {

	override fun migrate(db: SupportSQLiteDatabase) {
		db.execSQL(
			"ALTER TABLE `favourite_categories` ADD COLUMN `updated_at` INTEGER NOT NULL DEFAULT 0",
		)
		db.execSQL(
			"UPDATE `favourite_categories` SET `updated_at` = `created_at`",
		)
		db.execSQL(
			"ALTER TABLE `favourite_categories` ADD COLUMN `sync_id` TEXT NOT NULL DEFAULT ''",
		)
		db.execSQL(
			"UPDATE `favourite_categories` SET `sync_id` = '${FavouriteCategoryEntity.DEFAULT_SYNC_ID}' WHERE `category_id` = 1 AND `deleted_at` = 0",
		)
		db.execSQL(
			"""UPDATE `favourite_categories` SET `sync_id` = lower(
				hex(randomblob(4)) || '-' ||
				hex(randomblob(2)) || '-4' ||
				substr(hex(randomblob(2)), 2) || '-' ||
				substr('89ab', 1 + (abs(random()) % 4), 1) ||
				substr(hex(randomblob(2)), 2) || '-' ||
				hex(randomblob(6))
			) WHERE `sync_id` = ''""",
		)
		db.execSQL(
			"CREATE UNIQUE INDEX IF NOT EXISTS `index_favourite_categories_sync_id` ON `favourite_categories` (`sync_id`)",
		)
	}
}
