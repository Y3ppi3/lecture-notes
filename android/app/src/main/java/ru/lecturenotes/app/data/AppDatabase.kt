package ru.lecturenotes.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(entities = [LectureEntity::class, BlockEntity::class], version = 2, exportSchema = true)
abstract class AppDatabase : RoomDatabase() {
    abstract fun lectureDao(): LectureDao

    companion object {
        /** v2: у лекции появилось пространство (аккаунт / демо-режим). Старые лекции — аккаунта. */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE lectures ADD COLUMN workspace TEXT NOT NULL DEFAULT '${Workspace.ACCOUNT}'")
            }
        }

        fun create(context: Context): AppDatabase =
            Room.databaseBuilder(context, AppDatabase::class.java, "lectures.db")
                .addMigrations(MIGRATION_1_2)
                .build()
    }
}
