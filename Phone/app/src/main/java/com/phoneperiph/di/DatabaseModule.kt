package com.phoneperiph.di

import android.content.Context
import androidx.room.Room
import com.phoneperiph.data.AppSettingsDao
import com.phoneperiph.data.PairedDeviceDao
import com.phoneperiph.data.PhonePeriphDatabase
import com.phoneperiph.data.SessionLogDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {
    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): PhonePeriphDatabase {
        return Room.databaseBuilder(
            context,
            PhonePeriphDatabase::class.java,
            "phoneperiph.db"
        ).build()
    }

    @Provides
    fun providePairedDeviceDao(db: PhonePeriphDatabase): PairedDeviceDao = db.pairedDeviceDao()

    @Provides
    fun provideAppSettingsDao(db: PhonePeriphDatabase): AppSettingsDao = db.appSettingsDao()

    @Provides
    fun provideSessionLogDao(db: PhonePeriphDatabase): SessionLogDao = db.sessionLogDao()
}
