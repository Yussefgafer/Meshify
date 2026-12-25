package com.p2p.meshify.receivers

import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import com.p2p.meshify.MeshifyApp
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.config.AppConfig
import com.p2p.meshify.core.common.util.RateLimiter
import com.p2p.meshify.core.crypto.KeystoreUnavailableException
import com.p2p.meshify.core.data.repository.PeerPublicKeyUnavailableException
import com.p2p.meshify.core.data.repository.PeerUnsupportedEncryptionException
import com.p2p.meshify.core.util.NotificationHelper
import com.p2p.meshify.core.util.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Secure BroadcastReceiver for handling inline reply actions from notifications.
 *
 * SECURITY FEATURES:
 * 1. HMAC Signature Validation - Prevents unauthorized intents
 * 2. Timestamp Validation - Prevents replay attacks (5-minute window)
 * 3. ChatId Validation - Ensures chat exists before sending
 * 4. Rate Limiting - Prevents flooding (10 replies/minute)
 * 5. Message Validation - Validates length and sanitizes content
 * 6. Proper Error Handling - Try/catch around all async operations
 * 7. Result Checking - Verifies sendMessage() result before showing success
 * 8. User Feedback - Success/error notifications with retry option
 */
class ReplyReceiver : BroadcastReceiver() {

    /**
     * Factory for the HMAC verifier. Test seam: [NotificationHelper] signs with
     * an AndroidKeyStore-backed key, which Robolectric cannot provide — tests
     * substitute a fake to exercise the orchestration paths past the signature
     * gate. The HMAC math itself is covered in core/data's NotificationHelperTest.
     */
    internal var notificationHelperFactory: (Context) -> NotificationHelper = { NotificationHelper(it) }

    /**
     * Factory for the reply-processing scope. Defaults to a shared [IO]-backed
     * scope; tests override this with a [StandardTestDispatcher]-backed scope
     * so coroutine work can be driven deterministically without sleeps.
     */
    internal var replyScopeFactory: (Context) -> CoroutineScope = {
        CoroutineScope(Dispatchers.IO + SupervisorJob())
    }

    /**
     * Factory for the background-retry scope. Defaults to the shared
     * companion [retryScope]; tests override this with a
     * [kotlinx.coroutines.test.TestDispatcher]-backed scope so the backoff
     * delay runs on virtual time and retry success can be asserted
     * deterministically.
     */
    internal var retryScopeFactory: (Context) -> CoroutineScope = { retryScope }

    /**
     * Sink for success notifications in tests. The production path still posts
     * through `NotificationManagerCompat`; tests may inject a sink to avoid
     * Robolectric shadow-notification flakiness.
     */
    internal var successNotificationSink: ((Context, String) -> Unit)? = null

    /**
     * Sink for error notifications in tests. Same rationale as
     * [successNotificationSink].
     */
    internal var errorNotificationSink: ((Context, String) -> Unit)? = null

    companion object {
        // Changed from 5 minutes to 15 minutes to accommodate delayed user responses
        private const val SIGNATURE_MAX_AGE_MINUTES = 15L
        private const val SIGNATURE_MAX_AGE_MS = SIGNATURE_MAX_AGE_MINUTES * 60 * 1000L

        @androidx.annotation.VisibleForTesting
        internal const val MAX_REPLIES_PER_MINUTE = 10

        // Rate limiter scope for lifecycle management
        private val rateLimiterScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

        // Shared retry scope to prevent memory leak
        private val retryScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

        // Rate limiter: 10 replies per minute per chat, max 10000 identifiers to prevent memory exhaustion
        private val replyRateLimiter = RateLimiter(
            maxRequests = MAX_REPLIES_PER_MINUTE,
            windowMs = 60 * 1000L,
            maxIdentifiers = 10000,
            scope = rateLimiterScope
        )

        /**
         * Cleanup resources to prevent memory leaks.
         * Call this when the application is shutting down.
         */
        fun cleanup() {
            replyRateLimiter.close()
            rateLimiterScope.cancel()
            retryScope.cancel()
        }

        /**
         * Validate Base64 signature format.
         * @param str The string to validate
         * @return true if valid Base64, false otherwise
         */
        private fun isValidBase64(str: String): Boolean {
            return try {
                Base64.decode(str, Base64.NO_WRAP)
                true
            } catch (e: IllegalArgumentException) {
                false
            }
        }

        /**
         * Show a Toast on the main looper. Reply processing runs on
         * Dispatchers.IO, which has no Looper, and `Toast.makeText`
         * throws `IllegalStateException` on such a thread. Posting via a
         * main-looper [Handler] makes the Toast display on device, and
         * every failure is caught and logged here so a Toast problem can
         * never escape into the send/retry error handling (which would
         * otherwise report a delivered message as failed and resend it).
         */
        private fun showToastOnMain(context: Context, message: String) {
            try {
                val appContext = context.applicationContext
                Handler(Looper.getMainLooper()).post {
                    try {
                        Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
                    } catch (e: Exception) {
                        Logger.e("ReplyReceiver -> Failed to show toast", e)
                    }
                }
            } catch (e: Exception) {
                Logger.e("ReplyReceiver -> Failed to dispatch toast", e)
            }
        }

        /**
         * Resolve the "Reply sent" Toast text without throwing. Resolving
         * the string at a fallback Toast site (in particular inside the
         * poster catch block) must never propagate into the caller's
         * send-failure handling, so a resolution failure yields null and
         * the Toast is simply skipped.
         */
        private fun replySentToastMessage(context: Context): String? =
            try {
                context.getString(R.string.notification_reply_sent_toast)
            } catch (e: Exception) {
                Logger.e("ReplyReceiver -> Failed to resolve reply sent toast text", e)
                null
            }

        private fun showReplySentToast(context: Context) {
            replySentToastMessage(context)?.let { showToastOnMain(context, it) }
        }

        /**
         * Post the final "Reply Sent" notification under the original
         * message notification's id, so Android replaces that notification
         * instead of leaving its RemoteInput reply field stuck in the
         * in-progress spinner state next to a second confirmation.
         *
         * The replacement reuses the channel the original message
         * notification was posted on and sets only-alert-once, so it never
         * re-alerts louder than the user's sound/vibrate choice. When no
         * active notification exists for the chat (the user dismissed it),
         * nothing is posted: a confirmation must not resurrect a dismissed
         * notification, loudly or otherwise. When the channel lookup
         * itself fails, the original is cancelled and a Toast is shown
         * instead, so its spinner state cannot linger. If the replacement
         * cannot be posted, the original is cancelled so the spinner state
         * is still cleared, and a Toast gives the feedback instead.
         *
         * Shared by the immediate send path and a successful background
         * retry. Returns true only when the notification was posted.
         */
        private fun postReplySuccessNotification(
            context: Context,
            chatId: String,
            replyText: String,
        ): Boolean {
            val previewText =
                if (replyText.length > 50) {
                    "${replyText.take(50)}..."
                } else {
                    replyText
                }

            val notificationId = NotificationHelper.messageNotificationId(chatId)

            // Distinguish a dismissed notification from a failed lookup:
            // - Absent: no active notification to finalize. Never resurrect
            //   a dismissed notification as a loud success confirmation.
            // - Unavailable: the lookup itself failed, so a notification
            //   may still be active with its reply spinner stuck. Cancel it
            //   and Toast instead of leaving it spinning forever.
            val channelId =
                when (val existing = NotificationHelper.existingMessageNotificationChannel(context, chatId)) {
                    is NotificationHelper.ExistingMessageChannel.Available -> existing.channelId
                    NotificationHelper.ExistingMessageChannel.Absent -> {
                        Logger.d("ReplyReceiver -> No active notification for chat, skipping success confirmation")
                        return false
                    }
                    NotificationHelper.ExistingMessageChannel.Unavailable -> {
                        Logger.e("ReplyReceiver -> Could not look up existing notification channel, cancelling original")
                        try {
                            NotificationManagerCompat.from(context).cancel(notificationId)
                        } catch (cancelException: Exception) {
                            Logger.e("ReplyReceiver -> Failed to cancel original notification after channel lookup failure", cancelException)
                        }
                        showReplySentToast(context)
                        return false
                    }
                }

            return try {
                val chatIntent =
                    Intent(context, com.p2p.meshify.MainActivity::class.java).apply {
                        flags =
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP
                        putExtra(NotificationHelper.EXTRA_CHAT_PEER_ID, chatId)
                    }
                val chatPendingIntent =
                    PendingIntent.getActivity(
                        context,
                        notificationId,
                        chatIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )

                val notification =
                    NotificationCompat.Builder(context, channelId)
                        .setSmallIcon(android.R.drawable.stat_notify_chat)
                        .setContentTitle(context.getString(R.string.notification_reply_sent_title))
                        .setContentText(context.getString(R.string.notification_reply_sent_text, previewText))
                        .setAutoCancel(true)
                        .setOnlyAlertOnce(true)
                        .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                        .setContentIntent(chatPendingIntent)
                        .build()

                val notificationManager = NotificationManagerCompat.from(context)
                val posted = notificationManager.postNotificationWrapper(notificationId, notification)

                // Fallback if notification fails: cancel the original so its
                // in-progress reply state does not linger in the shade.
                if (!posted) {
                    notificationManager.cancel(notificationId)
                    showReplySentToast(context)
                }
                posted
            } catch (e: Exception) {
                Logger.e("ReplyReceiver -> Failed to show success notification", e)
                try {
                    NotificationManagerCompat.from(context).cancel(notificationId)
                } catch (cancelException: Exception) {
                    Logger.e("ReplyReceiver -> Failed to cancel original notification after success post failure", cancelException)
                }
                // Always provide feedback (dispatched on the main looper;
                // neither the string resolution nor showToastOnMain
                // throws, so nothing escapes this poster into the
                // caller's send-failure handling)
                showReplySentToast(context)
                false
            }
        }
    }

    /**
     * Schedule retry with exponential backoff for failed replies.
     * Runs on [retryScopeFactory]; in production that is the shared
     * companion scope, in tests a virtual-time scope.
     * @param context Application context
     * @param chatId The chat identifier
     * @param message The message text to retry sending
     * @param retryCount Current retry attempt (0-2)
     */
    private fun scheduleRetry(context: Context, chatId: String, message: String, retryCount: Int = 0) {
        // Exponential backoff: 1s, 2s, 4s, capped at 30 seconds
        val delayMs = minOf(30000L, 1000L * (1L shl retryCount))

        retryScopeFactory(context).launch {
            delay(delayMs)

            try {
                val app = context.applicationContext as? MeshifyApp
                    ?: run {
                        Logger.e("ReplyReceiver -> Application context lost during retry, cannot proceed")
                        return@launch
                    }
                val repository = app.chatRepository
                val chatDao = app.database.chatDao()
                val chat = chatDao.getChatById(chatId)

                if (chat != null) {
                    val result = repository.sendMessage(chatId, chat.peerName, message)
                    when {
                        result.isSuccess -> {
                            // Finalize the notification for this chat instead of
                            // leaving the earlier error (and any stale reply
                            // state) in the shade beside a silent send.
                            Logger.d("ReplyReceiver -> Retry sent successfully")
                            postReplySuccessNotification(context, chatId, message)
                        }
                        result.isFailure && retryCount < 3 -> {
                            scheduleRetry(context, chatId, message, retryCount + 1)
                        }
                        result.isFailure -> {
                            // Final failure after 3 retries
                            Logger.e("ReplyReceiver -> Failed after 3 retries for chat")
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (retryCount < 3) {
                    scheduleRetry(context, chatId, message, retryCount + 1)
                } else {
                    Logger.e("ReplyReceiver -> Retry exhausted after exception", e)
                }
            }
        }
    }

    /**
     * Map a send failure to the user-facing reply error string. Callers
     * pass their own fallback because a `Result` failure and a thrown
     * exception surface different generic messages.
     */
    private fun replyErrorMessage(
        context: Context,
        error: Throwable?,
        fallbackRes: Int,
    ): String =
        when (error) {
            is java.net.UnknownHostException,
            is java.net.SocketTimeoutException,
            is java.io.IOException,
            -> context.getString(R.string.error_reply_network)
            is java.security.GeneralSecurityException -> context.getString(R.string.error_reply_security)
            is KeystoreUnavailableException ->
                context.getString(R.string.error_device_identity_unavailable) + " " +
                    context.getString(R.string.error_device_identity_unavailable_hint)
            is PeerUnsupportedEncryptionException -> context.getString(R.string.error_peer_encryption_unsupported)
            is PeerPublicKeyUnavailableException -> context.getString(R.string.error_encryption_key_pending)
            else -> context.getString(fallbackRes)
        }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "com.p2p.meshify.REPLY_ACTION") {
            Logger.d("ReplyReceiver -> Invalid action: ${intent.action}")
            return
        }

        // Extract intent data
        val chatId = intent.getStringExtra("chat_id")
        val signature = intent.getStringExtra("signature")
        val timestamp = intent.getLongExtra("timestamp", 0L)

        // Extract reply text early so it can be preserved in error notifications
        val remoteInput = RemoteInput.getResultsFromIntent(intent)
        val replyText = remoteInput?.getCharSequence(NotificationHelper.KEY_TEXT_REPLY)?.toString()

        // Validate required fields
        if (chatId.isNullOrBlank()) {
            Logger.e("ReplyReceiver -> Missing chat_id")
            showReplyErrorNotification(context, context.getString(R.string.error_reply_invalid_chat), null, replyText)
            return
        }

        if (signature.isNullOrBlank()) {
            Logger.e("ReplyReceiver -> Missing signature")
            showReplyErrorNotification(context, context.getString(R.string.error_reply_invalid_message), null, replyText)
            return
        }

        // Validate signature is valid Base64 format
        if (!isValidBase64(signature)) {
            Logger.e("ReplyReceiver -> Invalid Base64 signature format")
            showReplyErrorNotification(context, context.getString(R.string.error_reply_unauthorized), null, replyText)
            return
        }

        // Validate signature using NotificationHelper FIRST. The HMAC
        // covers the timestamp itself and is age-independent, so a
        // genuinely signed intent from a notification verifies regardless
        // of age. Only a verified intent may be trusted with the chat id:
        // every rejection after this gate posts under the chat's
        // notification id and replaces the original, while a failed
        // verification keeps a null chat id (timestamp-based id) so a
        // forged intent can never replace a legitimate notification.
        val notificationHelper = notificationHelperFactory(context)
        if (!notificationHelper.verifyReplySignature(chatId, signature, timestamp)) {
            Logger.e("ReplyReceiver -> Signature verification failed") // No chatId for security
            showReplyErrorNotification(context, context.getString(R.string.error_reply_not_authorized), null, replyText)
            return
        }

        // Validate timestamp (prevent replay attacks AND future timestamps)
        val now = System.currentTimeMillis()
        val age = now - timestamp

        // Reject future timestamps (clock manipulation attack)
        if (age < 0) {
            Logger.e("ReplyReceiver -> Future timestamp detected, rejecting")
            showReplyErrorNotification(context, context.getString(R.string.error_reply_invalid_timestamp), chatId, replyText)
            return
        }

        // Reject expired timestamps. The intent is verified by now, so
        // the error replaces the original notification like any other
        // verified rejection instead of stranding its reply spinner.
        if (age > SIGNATURE_MAX_AGE_MS) {
            Logger.e("ReplyReceiver -> Expired timestamp, age: ${age}ms")
            showReplyErrorNotification(context, context.getString(R.string.error_reply_expired), chatId, replyText)
            return
        }

        // Validate chat exists in database
        // CRITICAL FIX: Move chat validation inside IO coroutine to prevent ANR
        // BroadcastReceiver.onReceive() returns immediately after launching coroutine
        // Safe cast to prevent ClassCastException
        val app = context.applicationContext as? MeshifyApp
            ?: run {
                Logger.e("ReplyReceiver -> Application context is not MeshifyApp, cannot proceed")
                showReplyErrorNotification(context, context.getString(R.string.error_reply_unknown), chatId, replyText)
                return
            }

        // Rate limiting check (before launching coroutine)
        if (!replyRateLimiter.allowRequest(chatId)) {
            Logger.w("Rate limit exceeded", "ReplyReceiver")
            showReplyErrorNotification(context, context.getString(R.string.error_reply_rate_limited), chatId, replyText)
            return
        }

        if (replyText.isNullOrBlank()) {
            Logger.e("Empty reply text", null, "ReplyReceiver")
            showReplyErrorNotification(context, context.getString(R.string.error_reply_empty), chatId, replyText)
            return
        }

        // Validate message length
        if (replyText.length > 10000) {
            Logger.e("Message too long", null, "ReplyReceiver")
            showReplyErrorNotification(context, context.getString(R.string.error_reply_too_long), chatId, replyText)
            return
        }

        // Sanitize message (remove control characters, trim whitespace)
        val sanitizedText = replyText.trim()
            .replace(Regex("[\\x00-\\x1F\\x7F]"), "")

        if (sanitizedText.isBlank()) {
            Logger.e("Message empty after sanitization", null, "ReplyReceiver")
            showReplyErrorNotification(context, context.getString(R.string.error_reply_invalid_content), chatId, replyText)
            return
        }

        // Use goAsync() to prevent process death during reply processing.
        // In direct unit tests (not system dispatch), `goAsync()` may return null;
        // we tolerate that to keep BroadcastReceiver testable.
        val pendingResult = goAsync()
        val workScope = replyScopeFactory(context)
        workScope.launch {
            try {
                // Safe cast inside coroutine as well
                val localApp = context.applicationContext as? MeshifyApp
                    ?: run {
                        Logger.e("ReplyReceiver -> Application context is not MeshifyApp inside coroutine")
                        withContext(Dispatchers.Main) {
                            showReplyErrorNotification(context, context.getString(R.string.error_reply_unknown), chatId, sanitizedText)
                        }
                        return@launch
                    }

                val repository = localApp.chatRepository
                val chatDao = localApp.database.chatDao()

                // Validate chat exists INSIDE coroutine (no main thread blocking).
                // withTimeout (not withTimeoutOrNull) so a slow SQLCipher lookup
                // is distinguished from a missing row: only an actual null is
                // "chat not found", while a timeout follows the retryable
                // failure path below instead of dropping the reply.
                val chat = try {
                    withTimeout(AppConfig.REPLY_CHAT_LOOKUP_TIMEOUT_MS) {
                        chatDao.getChatById(chatId)
                    }
                } catch (e: TimeoutCancellationException) {
                    Logger.e("ReplyReceiver -> Chat lookup timed out for reply", e)
                    val errorMessage = replyErrorMessage(context, e, R.string.error_reply_unknown)
                    withContext(Dispatchers.Main) {
                        showReplyErrorNotification(context, errorMessage, chatId, sanitizedText)
                    }
                    scheduleRetry(context, chatId, sanitizedText)
                    return@launch
                }

                if (chat == null) {
                    Logger.e("Chat not found", null, "ReplyReceiver")
                    withContext(Dispatchers.Main) {
                        showReplyErrorNotification(context, context.getString(R.string.error_reply_chat_not_found), chatId, sanitizedText)
                    }
                    return@launch
                }

                val result = repository.sendMessage(chatId, chat.peerName, sanitizedText)

                when {
                    result.isSuccess -> {
                        Logger.d("ReplyReceiver -> Reply sent successfully")
                        showReplySuccessNotification(context, chatId, sanitizedText)
                    }
                    result.isFailure -> {
                        val errorMessage =
                            replyErrorMessage(context, result.exceptionOrNull(), R.string.error_reply_send_failed)
                        Logger.e("ReplyReceiver -> Send failed: $errorMessage")
                        showReplyErrorNotification(context, errorMessage, chatId, sanitizedText)
                        // Schedule retry with exponential backoff
                        scheduleRetry(context, chatId, sanitizedText)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e("ReplyReceiver -> Exception sending reply", e)
                val errorMessage = replyErrorMessage(context, e, R.string.error_reply_unknown)
                showReplyErrorNotification(context, errorMessage, chatId, sanitizedText)
                // Schedule retry with exponential backoff
                scheduleRetry(context, chatId, sanitizedText)
            } finally {
                pendingResult?.finish()
            }
        }
    }

    /**
     * Show success notification after reply is sent. Delegates the posting
     * to the shared companion poster so a successful background retry
     * finalizes the notification the same way, and reports to the success
     * sink only when a notification was actually posted.
     */
    private fun showReplySuccessNotification(context: Context, chatId: String, replyText: String) {
        if (postReplySuccessNotification(context, chatId, replyText)) {
            successNotificationSink?.invoke(context, replyText)
        }
    }

    /**
     * Show error notification when reply fails, with retry option.
     *
     * When [chatId] is non-null the signature has been verified, so the
     * error is posted under the original message notification's id: it
     * replaces the notification whose RemoteInput reply field is stuck in
     * the in-progress spinner state instead of leaving it beside this
     * second notification. The replacement reuses the original channel
     * and sets only-alert-once. When [chatId] is null (rejection before
     * signature verification, where the chat id is untrusted) the error
     * keeps a timestamp-based id so a forged intent cannot replace a
     * legitimate notification.
     *
     * @param context Application context
     * @param error Error message to display
     * @param chatId Chat identifier for verified callers (optional, for retry navigation)
     * @param replyText Original reply text to preserve for retry (optional)
     */
    private fun showReplyErrorNotification(
        context: Context,
        error: String,
        chatId: String?,
        replyText: String? = null
    ) {
        val notificationId =
            chatId?.let { NotificationHelper.messageNotificationId(it) }
                ?: System.currentTimeMillis().toInt()

        var notificationManager: NotificationManagerCompat? = null
        var posted = false
        try {
            val retryIntent = Intent(context, com.p2p.meshify.MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                chatId?.let { putExtra(NotificationHelper.EXTRA_CHAT_PEER_ID, it) }
                replyText?.let { putExtra(NotificationHelper.EXTRA_REPLY_TEXT, it) } // Preserve reply text for retry
                putExtra("retry-action", true)
            }

            val retryPendingIntent = PendingIntent.getActivity(
                context,
                System.currentTimeMillis().toInt(),
                retryIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            // Verified callers reuse the original channel. With no active
            // notification to reuse (dismissed) or no usable lookup result,
            // fall back to the silent channel so the retry is posted beside
            // nothing loudly; if that post fails, the cancel+Toast fallback
            // below still clears the original. Untrusted (null chatId)
            // errors keep the default channel.
            val channelId =
                if (chatId != null) {
                    when (val existing = NotificationHelper.existingMessageNotificationChannel(context, chatId)) {
                        is NotificationHelper.ExistingMessageChannel.Available -> existing.channelId
                        NotificationHelper.ExistingMessageChannel.Absent,
                        NotificationHelper.ExistingMessageChannel.Unavailable,
                        -> NotificationHelper.CHANNEL_ID_MESSAGES_SILENT
                    }
                } else {
                    NotificationHelper.CHANNEL_ID_MESSAGES
                }

            val notification = NotificationCompat.Builder(context, channelId)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle(context.getString(R.string.notification_reply_failed_title))
                .setContentText(error)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ERROR)
                .setContentIntent(retryPendingIntent)
                .addAction(
                    android.R.drawable.ic_menu_send,
                    context.getString(R.string.notification_action_retry),
                    retryPendingIntent
                )
                .build()

            val manager = NotificationManagerCompat.from(context)
            notificationManager = manager
            posted = manager.postNotificationWrapper(notificationId, notification)
        } catch (e: Exception) {
            Logger.e("ReplyReceiver -> Failed to show error notification", e)
            posted = false
        }

        if (posted) {
            errorNotificationSink?.invoke(context, error)
        } else {
            if (chatId != null) {
                // The error could not replace the original: cancel the
                // original so its in-progress spinner state does not linger
                // in the shade.
                try {
                    (notificationManager ?: NotificationManagerCompat.from(context)).cancel(notificationId)
                } catch (e: Exception) {
                    Logger.e("ReplyReceiver -> Failed to cancel original notification after error post failure", e)
                }
            }
            // Toast the error so the failure is still visible, including
            // for pre-verification rejections whose post failed.
            showToastOnMain(context, error)
        }
    }
}

/**
 * Post a notification with error handling.
 * @param id Notification ID
 * @param notification Notification to post
 * @return true if notification was posted successfully, false otherwise
 */
private fun NotificationManagerCompat.postNotificationWrapper(id: Int, notification: Notification): Boolean {
    return try {
        notify(id, notification)
        true
    } catch (e: SecurityException) {
        Logger.e("ReplyReceiver -> Notification permission denied", e)
        false
    } catch (e: Exception) {
        Logger.e("ReplyReceiver -> Failed to post notification", e)
        false
    }
}
