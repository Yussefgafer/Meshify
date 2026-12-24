package com.p2p.meshify.di

import android.content.Context
import com.p2p.meshify.core.crypto.DeviceIdentity
import com.p2p.meshify.core.crypto.MessageCipher
import com.p2p.meshify.core.crypto.PeerPublicKeyStore
import com.p2p.meshify.core.data.local.MeshifyDatabase
import com.p2p.meshify.core.data.local.dao.ChatDao
import com.p2p.meshify.core.data.local.dao.MessageDao
import com.p2p.meshify.core.data.local.dao.PendingMessageDao
import com.p2p.meshify.core.data.repository.ChatRepositoryImpl
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.core.util.ForegroundChatState
import com.p2p.meshify.core.util.NotificationHelper
import com.p2p.meshify.domain.repository.IChatRepository
import com.p2p.meshify.domain.repository.IFileManager
import com.p2p.meshify.domain.repository.ISettingsRepository
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object RepositoryModule {
    @Provides
    @Singleton
    fun provideChatDao(database: MeshifyDatabase): ChatDao = database.chatDao()

    @Provides
    @Singleton
    fun provideMessageDao(database: MeshifyDatabase): MessageDao = database.messageDao()

    @Provides
    @Singleton
    fun providePendingMessageDao(database: MeshifyDatabase): PendingMessageDao = database.pendingMessageDao()

    /**
     * The one visible-chat state shared by the chat screen (which marks the
     * open conversation) and the repository (which suppresses its
     * notification). Binding the shared instance here keeps both sides on the
     * same object in production.
     */
    @Provides
    @Singleton
    fun provideForegroundChatState(): ForegroundChatState = ForegroundChatState.shared

    @Provides
    @Singleton
    fun provideChatRepository(
        @ApplicationContext context: Context,
        database: MeshifyDatabase,
        chatDao: ChatDao,
        messageDao: MessageDao,
        pendingMessageDao: PendingMessageDao,
        transportManager: TransportManager,
        fileManager: IFileManager,
        notificationHelper: NotificationHelper,
        settingsRepository: ISettingsRepository,
        messageCipher: MessageCipher?,
        peerPublicKeyStore: PeerPublicKeyStore,
        deviceIdentity: DeviceIdentity,
        foregroundChatState: ForegroundChatState,
    ): ChatRepositoryImpl =
        ChatRepositoryImpl(
            context = context,
            database = database,
            chatDao = chatDao,
            messageDao = messageDao,
            pendingMessageDao = pendingMessageDao,
            transportManager = transportManager,
            fileManager = fileManager,
            notificationHelper = notificationHelper,
            settingsRepository = settingsRepository,
            messageCipher = messageCipher,
            peerPublicKeyStore = peerPublicKeyStore,
            deviceIdentity = deviceIdentity,
            foregroundChatState = foregroundChatState,
        )

    @Provides
    @Singleton
    fun provideChatRepositoryAsInterface(repo: ChatRepositoryImpl): IChatRepository = repo
}
