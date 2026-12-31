package com.neuroverse.app.data.local

import androidx.room.Database
import androidx.room.RoomDatabase
import com.neuroverse.app.data.local.dao.CustomListDao
import com.neuroverse.app.data.local.dao.DownloadDao
import com.neuroverse.app.data.local.dao.HiddenTitleDao
import com.neuroverse.app.data.local.dao.ReminderDao
import com.neuroverse.app.data.local.dao.TitleRatingDao
import com.neuroverse.app.data.local.dao.WatchLaterDao
import com.neuroverse.app.data.local.dao.IdMappingDao
import com.neuroverse.app.data.local.dao.LocalMediaDao
import com.neuroverse.app.data.local.dao.ProfileDao
import com.neuroverse.app.data.local.dao.WatchProgressDao
import com.neuroverse.app.data.local.entity.CustomListEntity
import com.neuroverse.app.data.local.entity.CustomListItemEntity
import com.neuroverse.app.data.local.entity.DownloadEntity
import com.neuroverse.app.data.local.entity.HiddenTitleEntity
import com.neuroverse.app.data.local.entity.IdMappingEntity
import com.neuroverse.app.data.local.entity.LocalMediaEntity
import com.neuroverse.app.data.local.entity.ProfileEntity
import com.neuroverse.app.data.local.entity.ReminderEntity
import com.neuroverse.app.data.local.entity.TitleRatingEntity
import com.neuroverse.app.data.local.entity.WatchLaterEntity
import com.neuroverse.app.data.local.entity.WatchProgressEntity

@Database(
    entities = [
        WatchLaterEntity::class,
        DownloadEntity::class,
        IdMappingEntity::class,
        WatchProgressEntity::class,
        HiddenTitleEntity::class,
        CustomListEntity::class,
        CustomListItemEntity::class,
        ProfileEntity::class,
        ReminderEntity::class,
        TitleRatingEntity::class,
        LocalMediaEntity::class
    ],
    version = 11,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun watchLaterDao(): WatchLaterDao
    abstract fun downloadDao(): DownloadDao
    abstract fun idMappingDao(): IdMappingDao
    abstract fun watchProgressDao(): WatchProgressDao
    abstract fun hiddenTitleDao(): HiddenTitleDao
    abstract fun customListDao(): CustomListDao
    abstract fun profileDao(): ProfileDao
    abstract fun reminderDao(): ReminderDao
    abstract fun ratingDao(): TitleRatingDao
    abstract fun localMediaDao(): LocalMediaDao
}
