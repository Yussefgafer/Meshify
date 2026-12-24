package com.p2p.meshify.di

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.p2p.meshify.core.crypto.CryptoModule
import com.p2p.meshify.core.crypto.InMemoryKeysetProvider
import com.p2p.meshify.core.data.local.MeshifyDatabase
import com.p2p.meshify.domain.repository.IChatRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.inject.Singleton

/**
 * Lightweight smoke test for [RepositoryModule]: verifies that the DAO bindings
 * and ChatRepository resolve without breaking the graph and that scoping is
 * correct.
 *
 * Note: [dagger.hilt.InstallIn] has CLASS retention (verified with javap on
 * hilt-core-2.60.1.jar), so it cannot be checked by runtime reflection. This test
 * checks [dagger.Module] (RUNTIME) and the provider behavior.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class RepositoryModuleSmokeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private var database: MeshifyDatabase? = null

    @After
    fun tearDown() {
        database?.close()
    }

    @Test
    fun `RepositoryModule has dagger Module annotation`() {
        val ann = RepositoryModule::class.java.getAnnotation(dagger.Module::class.java)
        assertNotNull("RepositoryModule must have @Module", ann)
    }

    @Test
    fun `provideChatDao is singleton and delegates to database`() {
        val m =
            RepositoryModule::class.java.getDeclaredMethod(
                "provideChatDao",
                MeshifyDatabase::class.java,
            )
        assertNotNull(m.getAnnotation(Singleton::class.java))
        val db = AppModule.provideDatabase(context).also { database = it }
        assertNotNull(RepositoryModule.provideChatDao(db))
    }

    @Test
    fun `provideMessageDao is singleton and non-null`() {
        val m =
            RepositoryModule::class.java.getDeclaredMethod(
                "provideMessageDao",
                MeshifyDatabase::class.java,
            )
        assertNotNull(m.getAnnotation(Singleton::class.java))
        val db = AppModule.provideDatabase(context).also { database = it }
        assertNotNull(RepositoryModule.provideMessageDao(db))
    }

    @Test
    fun `providePendingMessageDao is singleton and non-null`() {
        val m =
            RepositoryModule::class.java.getDeclaredMethod(
                "providePendingMessageDao",
                MeshifyDatabase::class.java,
            )
        assertNotNull(m.getAnnotation(Singleton::class.java))
        val db = AppModule.provideDatabase(context).also { database = it }
        assertNotNull(RepositoryModule.providePendingMessageDao(db))
    }

    @Test
    fun `provideChatRepository is singleton and provideChatRepositoryAsInterface returns same instance`() {
        val mRepo =
            RepositoryModule::class.java.getDeclaredMethod(
                "provideChatRepository",
                Context::class.java,
                MeshifyDatabase::class.java,
                com.p2p.meshify.core.data.local.dao.ChatDao::class.java,
                com.p2p.meshify.core.data.local.dao.MessageDao::class.java,
                com.p2p.meshify.core.data.local.dao.PendingMessageDao::class.java,
                com.p2p.meshify.core.network.TransportManager::class.java,
                com.p2p.meshify.domain.repository.IFileManager::class.java,
                com.p2p.meshify.core.util.NotificationHelper::class.java,
                com.p2p.meshify.domain.repository.ISettingsRepository::class.java,
                com.p2p.meshify.core.crypto.MessageCipher::class.java,
                com.p2p.meshify.core.crypto.PeerPublicKeyStore::class.java,
                com.p2p.meshify.core.crypto.DeviceIdentity::class.java,
                com.p2p.meshify.core.util.ForegroundChatState::class.java,
            )
        assertNotNull(mRepo.getAnnotation(Singleton::class.java))

        val mIface =
            RepositoryModule::class.java.getDeclaredMethod(
                "provideChatRepositoryAsInterface",
                com.p2p.meshify.core.data.repository.ChatRepositoryImpl::class.java,
            )
        assertNotNull(mIface.getAnnotation(Singleton::class.java))

        val db = AppModule.provideDatabase(context).also { database = it }
        val chatDao = RepositoryModule.provideChatDao(db)
        val messageDao = RepositoryModule.provideMessageDao(db)
        val pendingDao = RepositoryModule.providePendingMessageDao(db)

        val settings = AppModule.provideSettingsRepository(context)
        val peerIds = AppModule.providePeerIdProvider(context)
        val identity = CryptoModule.provideDeviceIdentity(InMemoryKeysetProvider())
        val store = CryptoModule.providePeerPublicKeyStore(context)
        val cipher = CryptoModule.provideMessageCipher(identity, store)
        val transportManager = AppModule.provideTransportManager(context, settings, peerIds, identity, store)
        val fileManager = AppModule.provideFileManager(context)
        val notifications = AppModule.provideNotificationHelper(context)

        val repo =
            RepositoryModule.provideChatRepository(
                context = context,
                database = db,
                chatDao = chatDao,
                messageDao = messageDao,
                pendingMessageDao = pendingDao,
                transportManager = transportManager,
                fileManager = fileManager,
                notificationHelper = notifications,
                settingsRepository = settings,
                messageCipher = cipher,
                peerPublicKeyStore = store,
                deviceIdentity = identity,
                foregroundChatState = RepositoryModule.provideForegroundChatState(),
            )
        assertNotNull(repo)

        val iface: IChatRepository = RepositoryModule.provideChatRepositoryAsInterface(repo)
        assertNotNull(iface)
        assertSame("IChatRepository binding must be the same singleton instance", repo, iface)
    }
}
