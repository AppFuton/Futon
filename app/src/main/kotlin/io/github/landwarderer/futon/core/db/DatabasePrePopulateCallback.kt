package io.github.landwarderer.futon.core.db

import android.content.res.Resources
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.landwarderer.futon.R
import org.koitharu.kotatsu.parsers.model.SortOrder
import java.util.UUID

class DatabasePrePopulateCallback(private val resources: Resources) : RoomDatabase.Callback() {

	override fun onCreate(db: SupportSQLiteDatabase) {
		val now = System.currentTimeMillis()
		db.execSQL(
			"INSERT INTO favourite_categories (created_at, sort_key, title, `order`, track, show_in_lib, `deleted_at`, updated_at, sync_id) VALUES (?,?,?,?,?,?,?,?,?)",
			arrayOf(
				now,
				1,
				resources.getString(R.string.read_later),
				SortOrder.NEWEST.name,
				1,
				1,
				0L,
				now,
				UUID.randomUUID().toString(),
			)
		)
	}
}
