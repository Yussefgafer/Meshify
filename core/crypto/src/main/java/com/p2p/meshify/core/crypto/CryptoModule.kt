package com.p2p.meshify.core.crypto

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object CryptoModule {
    @Provides
    @Singleton
    fun provideKeysetProvider(
        @ApplicationContext context: Context,
    ): KeysetProvider = AndroidKeystoreKeysetProvider(context)

    @Provides
    @Singleton
    fun provideDeviceIdentity(keysetProvider: KeysetProvider): DeviceIdentity = DeviceIdentity(keysetProvider)

    @Provides
    @Singleton
    fun providePeerPublicKeyStore(
        @ApplicationContext context: Context,
    ): PeerPublicKeyStore = PeerPublicKeyStore(persistence = SharedPreferencesPeerKeyPersistence(context))

    @Provides
    @Singleton
    fun provideMessageCipher(
        deviceIdentity: DeviceIdentity,
        peerPublicKeyStore: PeerPublicKeyStore,
    ): MessageCipher = TinkMessageCipher(deviceIdentity, peerPublicKeyStore)
}
