package com.p2p.meshify.core.util

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.data.local.entity.MessageEntity
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

/**
 * Helper class for managing notifications.
 */
class NotificationHelper(
    private val context: Context,
) {
    companion object {
        const val CHANNEL_ID_MESSAGES = "meshify_messages"
        const val CHANNEL_ID_MESSAGES_NO_SOUND = "meshify_messages_no_sound"
        const val CHANNEL_ID_MESSAGES_NO_VIBRATE = "meshify_messages_no_vibrate"
        const val CHANNEL_ID_MESSAGES_SILENT = "meshify_messages_silent"
        const val CHANNEL_ID_CONNECTIONS = "meshify_connections"
        const val KEY_TEXT_REPLY = "text_reply"
        const val EXTRA_CHAT_PEER_ID = "chat_peer_id"
        const val EXTRA_REPLY_TEXT = "reply_text"
        private const val REPLY_SECRET_KEY_ALIAS = "meshify_reply_key"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ROTATION_INTERVAL_MS = 30 * 24 * 60 * 60 * 1000L // 30 days
        private const val KEY_TIMESTAMP_KEY = "meshify_key_timestamp"
        private const val PREFS_NAME = "notification_helper"

        /**
         * The single notification id used for a chat's message notification.
         * [showMessageNotification] posts under this id, and a reply
         * outcome (sent or failed) must post under the same id so Android
         * replaces the original notification (including its RemoteInput
         * reply action) instead of leaving it beside a second notification.
         */
        fun messageNotificationId(chatId: String): Int = chatId.hashCode()

        /**
         * The message channel variant for the user's sound/vibrate choice.
         * Shared by [showMessageNotification] and reply-outcome
         * replacements so an update never re-alerts on a louder channel
         * than the one the user selected.
         */
        fun messageChannelId(
            playSound: Boolean,
            vibrate: Boolean,
        ): String =
            when {
                playSound && vibrate -> CHANNEL_ID_MESSAGES
                playSound -> CHANNEL_ID_MESSAGES_NO_VIBRATE
                vibrate -> CHANNEL_ID_MESSAGES_NO_SOUND
                else -> CHANNEL_ID_MESSAGES_SILENT
            }

        /**
         * The channel of the currently posted message notification for
         * [chatId], when one is active. Reply outcomes reuse it so the
         * replacement honours the sound/vibrate choice the original was
         * posted with.
         *
         * Returns [ExistingMessageChannel.Absent] when no active
         * notification exists for the chat (for example the user
         * dismissed it) and [ExistingMessageChannel.Unavailable] when
         * the lookup cannot be performed. Callers must not substitute a
         * louder default channel for either: an absent success
         * confirmation is skipped entirely instead of resurrecting a
         * dismissed notification, and errors fall back to the silent
         * channel.
         */
        fun existingMessageNotificationChannel(
            context: Context,
            chatId: String,
        ): ExistingMessageChannel {
            val manager =
                try {
                    context.getSystemService(NotificationManager::class.java)
                } catch (e: Exception) {
                    Logger.e("NotificationHelper -> Failed to read existing notification channel", e)
                    return ExistingMessageChannel.Unavailable
                } ?: return ExistingMessageChannel.Unavailable

            val activeNotifications =
                try {
                    manager.activeNotifications
                } catch (e: Exception) {
                    Logger.e("NotificationHelper -> Failed to read existing notification channel", e)
                    return ExistingMessageChannel.Unavailable
                } ?: return ExistingMessageChannel.Unavailable

            val notification =
                activeNotifications
                    .firstOrNull { it.id == messageNotificationId(chatId) }
                    ?.notification
                    ?: return ExistingMessageChannel.Absent

            val channelId = notification.channelId?.takeIf { it.isNotBlank() }
                ?: return ExistingMessageChannel.Unavailable

            return ExistingMessageChannel.Available(channelId)
        }
    }

    /**
     * Result of looking up the channel of a chat's active message
     * notification. [Absent] (the user dismissed it) and [Unavailable]
     * (the lookup itself failed, which some OEM builds throw on) must
     * stay distinct: an absent notification needs no action, while an
     * unavailable lookup leaves a possibly-present notification that
     * the caller must still clear.
     */
    sealed interface ExistingMessageChannel {
        data class Available(
            val channelId: String,
        ) : ExistingMessageChannel

        data object Absent : ExistingMessageChannel

        data object Unavailable : ExistingMessageChannel
    }

    fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val messageChannelNames =
                mapOf(
                    CHANNEL_ID_MESSAGES to R.string.notification_channel_messages,
                    CHANNEL_ID_MESSAGES_NO_SOUND to R.string.notification_channel_messages_no_sound,
                    CHANNEL_ID_MESSAGES_NO_VIBRATE to R.string.notification_channel_messages_no_vibrate,
                    CHANNEL_ID_MESSAGES_SILENT to R.string.notification_channel_messages_silent,
                )
            val messageChannels =
                listOf(
                    Triple(CHANNEL_ID_MESSAGES, true, true),
                    Triple(CHANNEL_ID_MESSAGES_NO_SOUND, false, true),
                    Triple(CHANNEL_ID_MESSAGES_NO_VIBRATE, true, false),
                    Triple(CHANNEL_ID_MESSAGES_SILENT, false, false),
                ).map { (id, sound, vibrate) ->
                    NotificationChannel(id, context.getString(messageChannelNames.getValue(id)), NotificationManager.IMPORTANCE_HIGH)
                        .apply {
                            description = context.getString(R.string.notification_channel_messages_desc)
                            enableLights(true)
                            enableVibration(vibrate)
                            setShowBadge(true)
                            if (!sound) setSound(null, null)
                        }
                }

            val connectionsChannel =
                NotificationChannel(
                    CHANNEL_ID_CONNECTIONS,
                    "Connections",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = "Peer connection/disconnection notifications"
                }

            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannels(messageChannels + listOf(connectionsChannel))
        }
    }

    /**
     * Get or create the HMAC secret key from Android Keystore.
     * This key is used to sign reply intents to prevent unauthorized replies.
     * Keys are automatically rotated every 30 days for enhanced security.
     */
    private fun getReplySecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val keyTimestamp = prefs.getLong(KEY_TIMESTAMP_KEY, 0L)

        // Rotate key if older than rotation interval
        if (System.currentTimeMillis() - keyTimestamp > KEY_ROTATION_INTERVAL_MS) {
            keyStore.deleteEntry(REPLY_SECRET_KEY_ALIAS)
            Logger
                .d(
                    "NotificationHelper -> Rotated reply secret key (age: ${(System.currentTimeMillis() - keyTimestamp) / 1000 / 60 / 60 / 24} days)",
                )
        }

        // Check if key already exists
        val existingEntry = keyStore.getEntry(REPLY_SECRET_KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existingEntry?.secretKey != null) {
            return existingEntry.secretKey
        }

        // Generate new key. AndroidKeyStore requires a KeyGenParameterSpec and
        // persists the generated key under REPLY_SECRET_KEY_ALIAS itself.
        val spec =
            KeyGenParameterSpec.Builder(
                REPLY_SECRET_KEY_ALIAS,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
            )
        spec.setKeySize(256)
        spec.setDigests(KeyProperties.DIGEST_SHA256)
        val keyGenerator = KeyGenerator.getInstance("HmacSHA256", KEYSTORE_PROVIDER)
        keyGenerator.init(spec.build())
        return keyGenerator.generateKey().also {
            prefs.edit().putLong(KEY_TIMESTAMP_KEY, System.currentTimeMillis()).apply()
            Logger.d("NotificationHelper -> Generated new reply secret key")
        }
    }

    /**
     * Generate HMAC signature for reply intent.
     * This signature prevents unauthorized intents from sending replies.
     *
     * @param chatId The chat ID to sign
     * @param timestamp The timestamp to include in the signature (prevents replay attacks)
     * @return Base64-encoded HMAC signature
     */
    fun generateReplySignature(
        chatId: String,
        timestamp: Long,
    ): String {
        val secretKey = getReplySecretKey()
        val mac = Mac.getInstance("HmacSHA256").apply { init(secretKey) }
        // Use delimiter to prevent collision attacks
        val data = "$chatId:$timestamp"
        val signature = mac.doFinal(data.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(signature, Base64.NO_WRAP)
    }

    /**
     * Verify HMAC signature for reply intent.
     *
     * @param chatId The chat ID that was signed
     * @param signature The Base64-encoded signature to verify
     * @param timestamp The timestamp that was signed
     * @return true if signature is valid, false otherwise
     */
    fun verifyReplySignature(
        chatId: String,
        signature: String,
        timestamp: Long,
    ): Boolean =
        try {
            val expectedSignature = generateReplySignature(chatId, timestamp)
            // Compare decoded bytes, not Base64 strings
            val signatureBytes = Base64.decode(signature, Base64.NO_WRAP)
            val expectedBytes = Base64.decode(expectedSignature, Base64.NO_WRAP)
            // Use constant-time comparison on raw bytes
            java.security.MessageDigest.isEqual(signatureBytes, expectedBytes)
        } catch (e: Exception) {
            Logger.e("NotificationHelper -> Signature verification failed", e)
            false
        }

    /**
     * Create a notification with reply action for incoming messages.
     * Includes HMAC signature to prevent unauthorized replies.
     */
    fun showMessageNotification(
        senderName: String,
        message: MessageEntity,
        playSound: Boolean = true,
        vibrate: Boolean = true,
    ) {
        val channelId = messageChannelId(playSound, vibrate)
        val timestamp = System.currentTimeMillis()
        val signature = generateReplySignature(message.chatId, timestamp)

        // Create reply intent with HMAC signature for security
        val replyIntent =
            Intent("com.p2p.meshify.REPLY_ACTION").apply {
                // Explicit component: Android 14+ rejects a mutable PendingIntent
                // backed by an implicit Intent, and the receiver is app-private.
                setClassName(context.packageName, "com.p2p.meshify.receivers.ReplyReceiver")
                putExtra("chat_id", message.chatId)
                putExtra("signature", signature)
                putExtra("timestamp", timestamp)
            }

        // Create PendingIntent for reply action. It must be mutable: Android
        // rejects a notification whose action has remote inputs (inline reply)
        // when the PendingIntent is immutable. That failure escapes
        // showMessageNotification after the message row is committed, so the
        // save reports failure and skips the ACK while no notification posts.
        val replyPendingIntent =
            PendingIntent.getBroadcast(
                context,
                messageNotificationId(message.chatId),
                replyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )

        // Create remote input for inline reply
        val remoteInput =
            androidx.core.app.RemoteInput
                .Builder(KEY_TEXT_REPLY)
                .apply {
                    setLabel("Type your reply...")
                }.build()

        // Create reply action
        val replyAction =
            NotificationCompat.Action
                .Builder(
                    android.R.drawable.ic_menu_send,
                    "Reply",
                    replyPendingIntent,
                ).addRemoteInput(remoteInput)
                .build()

        // Note: this module cannot reference app classes, so the intent targets
        // com.p2p.meshify.MainActivity by class-name string.
        val chatIntent =
            Intent().apply {
                setClassName(context.packageName, "com.p2p.meshify.MainActivity")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(EXTRA_CHAT_PEER_ID, message.chatId)
            }

        val pendingIntent =
            PendingIntent.getActivity(
                context,
                messageNotificationId(message.chatId),
                chatIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        // Create a public version for lock screen (no PII)
        val publicNotification =
            NotificationCompat
                .Builder(context, channelId)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(context.getString(R.string.notification_new_message))
                .setContentText(context.getString(R.string.notification_new_message_text))
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .build()

        val notification =
            NotificationCompat
                .Builder(context, channelId)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(senderName)
                .setContentText(message.text ?: "[Image]")
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicNotification)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .addAction(replyAction)
                .build()

        try {
            NotificationManagerCompat.from(context).notify(messageNotificationId(message.chatId), notification)
        } catch (e: SecurityException) {
            Logger.e("NotificationHelper -> Permission denied for notification")
        }
    }
}
