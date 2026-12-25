package com.p2p.meshify.di

import android.content.Context
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.p2p.meshify.core.crypto.DeviceIdentity
import com.p2p.meshify.core.crypto.PeerPublicKeyStore
import com.p2p.meshify.core.data.local.MeshifyDatabase
import com.p2p.meshify.core.data.local.SqlCipherOpenHelperFactory
import com.p2p.meshify.core.common.security.SimplePeerIdProvider
import com.p2p.meshify.core.common.util.AndroidStringResourceProvider
import com.p2p.meshify.core.common.util.StringResourceProvider
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.core.network.WifiStateCheckerImpl
import com.p2p.meshify.core.domain.interfaces.WifiStateChecker
import com.p2p.meshify.core.util.NotificationHelper
import com.p2p.meshify.domain.repository.IFileManager
import com.p2p.meshify.domain.repository.ISettingsRepository
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import javax.inject.Named
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): MeshifyDatabase {
        return Room.databaseBuilder(context, MeshifyDatabase::class.java, "meshify.db")
            .addMigrations(*MeshifyDatabase.MIGRATIONS)
            .openHelperFactory(SqlCipherOpenHelperFactory(context))
            .build()
    }

    @Provides
    @Singleton
    fun provideSettingsRepository(@ApplicationContext context: Context): ISettingsRepository {
        return com.p2p.meshify.core.data.repository.SettingsRepository(context)
    }

    @Provides
    @Singleton
    fun provideFileManager(@ApplicationContext context: Context): IFileManager {
        return com.p2p.meshify.core.data.repository.FileManagerImpl(context)
    }

    @Provides
    @Singleton
    fun provideNotificationHelper(@ApplicationContext context: Context): NotificationHelper {
        return NotificationHelper(context).apply { createNotificationChannels() }
    }

    @Provides
    @Singleton
    fun providePeerIdProvider(@ApplicationContext context: Context): SimplePeerIdProvider {
        return SimplePeerIdProvider(context)
    }

    @Provides
    @Singleton
    fun provideStringResourceProvider(@ApplicationContext context: Context): StringResourceProvider {
        return AndroidStringResourceProvider(context)
    }

    @Provides
    @Singleton
    fun provideWifiStateChecker(@ApplicationContext context: Context): WifiStateChecker {
        return WifiStateCheckerImpl(context)
    }

    @Provides
    @Named("io")
    fun provideIoDispatcher(): CoroutineDispatcher = Dispatchers.IO

    @Provides
    @Singleton
    fun provideTransportManager(
        @ApplicationContext context: Context,
        settingsRepository: ISettingsRepository,
        peerIdProvider: SimplePeerIdProvider,
        deviceIdentity: DeviceIdentity?,
        peerPublicKeyStore: PeerPublicKeyStore
    ): TransportManager {
        return TransportManager.createDefault(
            context,
            settingsRepository,
            peerIdProvider,
            deviceIdentity,
            peerPublicKeyStore
        )
    }
}
