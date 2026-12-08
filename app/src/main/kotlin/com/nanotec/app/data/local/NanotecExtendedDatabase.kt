package com.nanotec.app.data.local

import androidx.room.Database
import androidx.room.RoomDatabase

@Database(
    entities = [MemoryEntryEntity::class, ProviderConfigEntity::class, SkillEntity::class],
    version = 1,
    exportSchema = false
)
abstract class NanotecExtendedDatabase : RoomDatabase() {
    abstract fun extendedDao(): ExtendedDataDao
}
