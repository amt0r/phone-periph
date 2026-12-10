package com.phoneperiph.data

import androidx.room.Database
import androidx.room.RoomDatabase

@Database(
    entities = [
        PairedDevice::class,
        AppSettingsEntity::class,
        SessionLog::class
    ],
    version = 1,
    exportSchema = true
)
abstract class PhonePeriphDatabase : RoomDatabase() {
    abstract fun pairedDeviceDao(): PairedDeviceDao
    abstract fun appSettingsDao(): AppSettingsDao
    abstract fun sessionLogDao(): SessionLogDao
}
