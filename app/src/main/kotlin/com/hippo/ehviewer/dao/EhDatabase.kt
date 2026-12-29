/*
 * Copyright 2022 Moedog
 *
 * This file is part of EhViewer
 *
 * EhViewer is free software: you can redistribute it and/or
 * modify it under the terms of the GNU General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * EhViewer is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY
 * or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with EhViewer.
 * If not, see <https://www.gnu.org/licenses/>.
 */
package com.hippo.ehviewer.dao

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [BookmarkInfo::class, DownloadInfo::class, DownloadLabel::class, DownloadDirname::class, Filter::class, HistoryInfo::class, LocalFavoriteInfo::class, QuickSearch::class],
    version = 6,
    exportSchema = false,
)
abstract class EhDatabase : RoomDatabase() {
    abstract fun bookmarksDao(): BookmarksDao
    abstract fun downloadDirnameDao(): DownloadDirnameDao
    abstract fun downloadLabelDao(): DownloadLabelDao
    abstract fun downloadsDao(): DownloadsDao
    abstract fun filterDao(): FilterDao
    abstract fun historyDao(): HistoryDao
    abstract fun localFavoritesDao(): LocalFavoritesDao
    abstract fun quickSearchDao(): QuickSearchDao
}

internal val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE DOWNLOADS ADD COLUMN `UPDATE_STATE` INTEGER NOT NULL DEFAULT -1")
        db.execSQL("ALTER TABLE DOWNLOADS ADD COLUMN `NEWER_GID` INTEGER")
        // Seed from the offline pre-analysis candidate table when it exists:
        // candidates stay "not analyzed", everything else is treated as analyzed.
        val hasCandidates = db.query(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'OLD_VERSION_CANDIDATE'",
        ).use { it.moveToFirst() }
        if (hasCandidates) {
            db.execSQL("UPDATE DOWNLOADS SET `UPDATE_STATE` = 0 WHERE GID NOT IN (SELECT GID FROM OLD_VERSION_CANDIDATE)")
        }
    }
}

internal val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE DOWNLOADS ADD COLUMN `NEWER_TITLE` TEXT")
        db.execSQL("ALTER TABLE DOWNLOADS ADD COLUMN `NEWER_TOKEN` TEXT")
    }
}

internal val MAIN_DB_MIGRATIONS = arrayOf<Migration>(MIGRATION_4_5, MIGRATION_5_6)

fun buildMainDB(context: Context): EhDatabase {
    // TODO: Remove allowMainThreadQueries
    return Room.databaseBuilder(context, EhDatabase::class.java, "eh.db")
        .allowMainThreadQueries()
        .addMigrations(*MAIN_DB_MIGRATIONS)
        .build()
}
