package com.p2p.meshify.receivers

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.test.core.app.ApplicationProvider
import com.p2p.meshify.MeshifyApp
import com.p2p.meshify.core.common.R
import com.p2p.meshify.core.crypto.CryptoException
import com.p2p.meshify.core.data.local.entity.ChatEntity
import com.p2p.meshify.core.data.repository.ChatRepositoryImpl
import com.p2p.meshify.core.data.repository.PeerPublicKeyUnavailableException
import com.p2p.meshify.core.util.NotificationHelper
import com.p2p.meshify.core.util.Logger
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * ReplyReceiver unit tests under Robolectric.
 *
 * Robolectric cannot provide `AndroidKeyStore`, which `NotificationHelper`
 * uses for the HMAC secret key. We fake the verifier through the test seam
 * on `ReplyReceiver` so the orchestration paths past the signature gate are
 * fully exercised; the real HMAC math is covered by
 * `core/data:NotificationHelperTest`.
 *
 * Coverage here:
 * - wrong action, missing chat_id/signature, invalid Base64,
 *   future/expired timestamp, bad signature, empty/too-long body → error notification.
 * - valid path: `IChatRepository.sendMessage` success → success notification.
 * - repository failure → error notification.
 * - chat not found → localized error notification.
 * - background retry success → final Reply Sent notification. Retry
 *   backoff runs on virtual time through the retry-scope seam, so the
 *   suite stays deterministic without sleeps.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = TestReplyApp::class, sdk = [33])
class ReplyReceiverTest {

    private lateinit var app: TestReplyApp
    private lateinit var context: Context
    private lateinit var receiver: ReplyReceiver
    private lateinit var notificationHelper: NotificationHelper
    private lateinit var chatDao: com.p2p.meshify.core.data.local.dao.ChatDao
    private lateinit var repository: com.p2p.meshify.core.data.repository.ChatRepositoryImpl
    private lateinit var mainDispatcher: TestDispatcher
    private lateinit var testScheduler: TestCoroutineScheduler

    @Before
    fun setUp() {
        // Cancel the companion singleton scopes that a previous test may have
        // launched work on (e.g. scheduleRetry on the real IO dispatcher), so no
        // retry job from one test fires inside a later one.
        ReplyReceiver.cleanup()

        app = ApplicationProvider.getApplicationContext()
        context = app.applicationContext

        mockkStatic(android.util.Log::class)
        every { android.util.Log.e(any<String>(), any<String>()) } returns 0
        every { android.util.Log.e(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>()) } returns 0
        every { android.util.Log.w(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.d(any<String>(), any<String>()) } returns 0
        every { android.util.Log.d(any<String>(), any<String>(), any()) } returns 0
        every { android.util.Log.i(any<String>(), any<String>()) } returns 0
        every { android.util.Log.i(any<String>(), any<String>(), any()) } returns 0

        notificationHelper = mockk(relaxed = true)
        chatDao = mockk(relaxed = true)
        repository = mockk<com.p2p.meshify.core.data.repository.ChatRepositoryImpl>(relaxed = true)

        mainDispatcher = StandardTestDispatcher()
        testScheduler = mainDispatcher.scheduler

        Dispatchers.setMain(mainDispatcher)

        // Assign directly into the Application fields so onReceive can use them
        // without Hilt/transport startup.
        app.chatRepository = repository
        app.database = mockk(relaxed = true)
        every { app.database.chatDao() } returns chatDao

        receiver = ReplyReceiver()
        receiver.notificationHelperFactory = { notificationHelper }
        receiver.replyScopeFactory = {
            CoroutineScope(mainDispatcher + kotlinx.coroutines.SupervisorJob())
        }
        receiver.retryScopeFactory = {
            CoroutineScope(mainDispatcher + kotlinx.coroutines.SupervisorJob())
        }
    }

    @After
    fun tearDown() {
        unmockkAll()
        Dispatchers.resetMain()
    }

    private fun buildValidReplyIntent(
        chatId: String = "chat-1",
        signature: String = "valid-sig",
        timestamp: Long = System.currentTimeMillis(),
        text: String = "hello p2p"
    ): Intent {
        val intent = Intent("com.p2p.meshify.REPLY_ACTION").apply {
            putExtra("chat_id", chatId)
            putExtra("signature", signature)
            putExtra("timestamp", timestamp)
        }
        val remoteInput = RemoteInput.Builder(NotificationHelper.KEY_TEXT_REPLY).apply { setLabel("reply") }.build()
        RemoteInput.addResultsToIntent(arrayOf(remoteInput), intent, android.os.Bundle().apply {
            putCharSequence(NotificationHelper.KEY_TEXT_REPLY, text)
        })
        return intent
    }

    private fun shadowNotificationManager() =
        org.robolectric.Shadows.shadowOf(context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager)

    /** Posts the message notification exactly as NotificationHelper does: id NotificationHelper.messageNotificationId(chatId), with a RemoteInput reply action. */
    private fun postOriginalMessageNotification(
        chatId: String,
        channelId: String = NotificationHelper.CHANNEL_ID_MESSAGES,
    ) {
        val replyPendingIntent = android.app.PendingIntent.getBroadcast(
            context,
            NotificationHelper.messageNotificationId(chatId),
            Intent("com.p2p.meshify.REPLY_ACTION"),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE
        )
        val remoteInput = RemoteInput.Builder(NotificationHelper.KEY_TEXT_REPLY).apply { setLabel("reply") }.build()
        val replyAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_send,
            "Reply",
            replyPendingIntent
        ).addRemoteInput(remoteInput).build()
        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("peer-1")
            .setContentText("original message")
            .setAutoCancel(true)
            .addAction(replyAction)
            .build()
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager)
            .notify(NotificationHelper.messageNotificationId(chatId), notification)
    }

    /**
     * Makes every `NotificationManagerCompat.notify` throw, as it does when
     * notification permission is denied, while `cancel` still delegates to
     * the real manager so shadow state reflects the fallback cancellation.
     * Install after posting the original notification.
     */
    private fun installThrowingNotificationManager() {
        val throwingManager = spyk(NotificationManagerCompat.from(context))
        every { throwingManager.notify(any<Int>(), any<Notification>()) } throws
            SecurityException("notification permission denied")
        mockkStatic(NotificationManagerCompat::class)
        every { NotificationManagerCompat.from(any<Context>()) } returns throwingManager
    }

    @Test
    fun `wrong action returns immediately`() {
        val intent = Intent("other.action")
        receiver.onReceive(context, intent)
        testScheduler.advanceUntilIdle()
        verify(exactly = 0) { notificationHelper.verifyReplySignature(any(), any(), any()) }
    }

    @Test
    fun `missing chat_id shows invalid chat error`() {
        val intent = Intent("com.p2p.meshify.REPLY_ACTION").apply {
            putExtra("signature", "sig")
            putExtra("timestamp", System.currentTimeMillis())
        }
        val last = mutableListOf<String?>()
        receiver.errorNotificationSink = { _, text -> last += text }
        receiver.onReceive(context, intent)
        testScheduler.advanceUntilIdle()
        assertEquals(context.getString(R.string.error_reply_invalid_chat), last.last())
    }

    @Test
    fun `missing signature shows invalid message error`() {
        val intent = Intent("com.p2p.meshify.REPLY_ACTION").apply {
            putExtra("chat_id", "c1")
            putExtra("timestamp", System.currentTimeMillis())
        }
        val last = mutableListOf<String?>()
        receiver.errorNotificationSink = { _, text -> last += text }
        receiver.onReceive(context, intent)
        testScheduler.advanceUntilIdle()
        assertEquals(context.getString(R.string.error_reply_invalid_message), last.last())
    }

    @Test
    fun `invalid base64 signature shows unauthorized error`() {
        val intent = Intent("com.p2p.meshify.REPLY_ACTION").apply {
            putExtra("chat_id", "c1")
            putExtra("signature", "!!!not base64!!!")
            putExtra("timestamp", System.currentTimeMillis())
        }
        val last = mutableListOf<String?>()
        receiver.errorNotificationSink = { _, text -> last += text }
        receiver.onReceive(context, intent)
        testScheduler.advanceUntilIdle()
        assertEquals(context.getString(R.string.error_reply_unauthorized), last.last())
    }

    @Test
    fun `verified future timestamp replaces original with invalid timestamp error`() {
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns true
        postOriginalMessageNotification("c1")
        val intent = Intent("com.p2p.meshify.REPLY_ACTION").apply {
            putExtra("chat_id", "c1")
            putExtra("signature", "sig")
            putExtra("timestamp", System.currentTimeMillis() + 1000L)
        }
        val last = mutableListOf<String?>()
        receiver.errorNotificationSink = { _, text -> last += text }
        receiver.onReceive(context, intent)
        testScheduler.advanceUntilIdle()
        assertEquals(context.getString(R.string.error_reply_invalid_timestamp), last.last())

        val shadow = shadowNotificationManager()
        assertEquals("verified future-timestamp error must replace the original, not strand it", 1, shadow.size())
        val updated = shadow.getNotification(NotificationHelper.messageNotificationId("c1"))
        assertNotNull("error must be posted at the original notification id, not a timestamp id", updated)
        assertEquals(
            context.getString(R.string.notification_reply_failed_title),
            checkNotNull(updated).extras.getString(Notification.EXTRA_TITLE)
        )
    }

    @Test
    fun `verified expired timestamp replaces original with expired error`() {
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns true
        postOriginalMessageNotification("c1")
        val intent = Intent("com.p2p.meshify.REPLY_ACTION").apply {
            putExtra("chat_id", "c1")
            putExtra("signature", "sig")
            putExtra("timestamp", System.currentTimeMillis() - 16 * 60 * 1000L)
        }
        val last = mutableListOf<String?>()
        receiver.errorNotificationSink = { _, text -> last += text }
        receiver.onReceive(context, intent)
        testScheduler.advanceUntilIdle()
        assertEquals(context.getString(R.string.error_reply_expired), last.last())

        val shadow = shadowNotificationManager()
        assertEquals("verified expired error must replace the original, not strand it", 1, shadow.size())
        val updated = shadow.getNotification(NotificationHelper.messageNotificationId("c1"))
        assertNotNull(updated)
        assertEquals(
            context.getString(R.string.notification_reply_failed_title),
            checkNotNull(updated).extras.getString(Notification.EXTRA_TITLE)
        )
    }

    @Test
    fun `forged expired intent never replaces the legitimate notification`() {
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns false
        val chatId = "forged-expired"
        postOriginalMessageNotification(chatId)
        val intent = buildValidReplyIntent(
            chatId = chatId,
            timestamp = System.currentTimeMillis() - 16 * 60 * 1000L
        )
        val last = mutableListOf<String?>()
        receiver.errorNotificationSink = { _, text -> last += text }
        receiver.onReceive(context, intent)
        testScheduler.advanceUntilIdle()

        assertEquals(context.getString(R.string.error_reply_not_authorized), last.last())
        val original = shadowNotificationManager().getNotification(NotificationHelper.messageNotificationId(chatId))
        assertNotNull("forged intent must not replace the legitimate notification", original)
        assertEquals("peer-1", checkNotNull(original).extras.getString(Notification.EXTRA_TITLE))
    }

    @Test
    fun `invalid signature shows not authorized error`() {
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns false
        val intent = Intent("com.p2p.meshify.REPLY_ACTION").apply {
            putExtra("chat_id", "c1")
            putExtra("signature", "bad-sig")
            putExtra("timestamp", System.currentTimeMillis())
        }
        val last = mutableListOf<String?>()
        receiver.errorNotificationSink = { _, text -> last += text }
        receiver.onReceive(context, intent)
        testScheduler.advanceUntilIdle()
        assertEquals(context.getString(R.string.error_reply_not_authorized), last.last())
        verify(exactly = 1) { notificationHelper.verifyReplySignature("c1", "bad-sig", any()) }
    }

    @Test
    fun `empty reply text shows empty error`() {
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns true
        val intent = buildValidReplyIntent(text = "   ")
        val last = mutableListOf<String?>()
        receiver.errorNotificationSink = { _, text -> last += text }
        receiver.onReceive(context, intent)
        testScheduler.advanceUntilIdle()
        assertEquals(context.getString(R.string.error_reply_empty), last.last())
    }

    @Test
    fun `long reply text shows too long error`() {
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns true
        val intent = buildValidReplyIntent(text = "x".repeat(10001))
        val last = mutableListOf<String?>()
        receiver.errorNotificationSink = { _, text -> last += text }
        receiver.onReceive(context, intent)
        testScheduler.advanceUntilIdle()
        assertEquals(context.getString(R.string.error_reply_too_long), last.last())
    }

    @Test
    fun `valid path shows success notification`() {
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns true
        coEvery { chatDao.getChatById("c1") } returns ChatEntity(
            peerId = "c1",
            peerName = "peer-1",
            lastMessage = null,
            lastTimestamp = 0L
        )
        coEvery { repository.sendMessage("c1", "peer-1", "hello p2p", null) } returns kotlin.Result.success(Unit)
        postOriginalMessageNotification("c1")

        val successSink = mutableListOf<String?>()
        receiver.successNotificationSink = { _, text -> successSink += text }

        val intent = buildValidReplyIntent(chatId = "c1", text = "hello p2p")
        receiver.onReceive(context, intent)
        testScheduler.advanceUntilIdle()

        assertTrue("success sink must be invoked once", successSink.size == 1)
        assertEquals("hello p2p", successSink.last())

        val shadow = org.robolectric.Shadows.shadowOf(context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager)
        assertTrue("success notification must be posted", shadow.allNotifications.isNotEmpty())
        val last = shadow.allNotifications.last()
        assertEquals(context.getString(R.string.notification_reply_sent_title), last.extras.getString(Notification.EXTRA_TITLE))
        assertNotNull(
            "success notification must reuse the message notification id so it replaces the original",
            shadow.getNotification(NotificationHelper.messageNotificationId("c1"))
        )
        coVerify(exactly = 1) { repository.sendMessage("c1", "peer-1", "hello p2p", null) }
    }

    @Test
    fun `successful reply replaces original message notification without leaving a second notification`() {
        val chatId = "success-replaces-original"
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns true
        coEvery { chatDao.getChatById(chatId) } returns ChatEntity(
            peerId = chatId,
            peerName = "peer-1",
            lastMessage = null,
            lastTimestamp = 0L
        )
        coEvery { repository.sendMessage(chatId, "peer-1", "hello p2p", null) } returns kotlin.Result.success(Unit)
        postOriginalMessageNotification(chatId)
        assertEquals(1, shadowNotificationManager().size())

        val intent = buildValidReplyIntent(chatId = chatId, text = "hello p2p")
        receiver.onReceive(context, intent)
        testScheduler.advanceUntilIdle()

        val shadow = shadowNotificationManager()
        assertEquals("original must be replaced, not left alongside a second notification", 1, shadow.size())
        val updated = shadow.getNotification(NotificationHelper.messageNotificationId(chatId))
        assertNotNull("notification at the original id must survive as the final state", updated)
        val finalNotification = checkNotNull(updated)
        assertEquals(
            context.getString(R.string.notification_reply_sent_title),
            finalNotification.extras.getString(Notification.EXTRA_TITLE)
        )
        assertTrue(
            "final notification must carry no RemoteInput action, so Android clears the reply spinner",
            finalNotification.actions.isNullOrEmpty() || finalNotification.actions.all { it.remoteInputs.isNullOrEmpty() }
        )
        assertNotNull("success notification must open the chat when tapped", finalNotification.contentIntent)
        coVerify(exactly = 1) { repository.sendMessage(chatId, "peer-1", "hello p2p", null) }
    }

    @Test
    fun `successful reply with no active notification does not resurrect a confirmation`() {
        val chatId = "success-no-active-notification"
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns true
        coEvery { chatDao.getChatById(chatId) } returns ChatEntity(
            peerId = chatId,
            peerName = "peer-1",
            lastMessage = null,
            lastTimestamp = 0L
        )
        coEvery { repository.sendMessage(chatId, "peer-1", "hello p2p", null) } returns kotlin.Result.success(Unit)
        // Deliberately no original notification: the user dismissed it.

        val successSink = mutableListOf<String?>()
        receiver.successNotificationSink = { _, text -> successSink += text }

        val intent = buildValidReplyIntent(chatId = chatId, text = "hello p2p")
        receiver.onReceive(context, intent)
        testScheduler.advanceUntilIdle()

        assertEquals(
            "no confirmation may be resurrected for a dismissed notification",
            0,
            shadowNotificationManager().size()
        )
        assertTrue("success sink must not fire when nothing was posted", successSink.isEmpty())
        coVerify(exactly = 1) { repository.sendMessage(chatId, "peer-1", "hello p2p", null) }
    }

    @Test
    fun `success with failed channel lookup cancels original and toasts`() {
        val chatId = "success-lookup-failure"
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns true
        coEvery { chatDao.getChatById(chatId) } returns ChatEntity(
            peerId = chatId,
            peerName = "peer-1",
            lastMessage = null,
            lastTimestamp = 0L
        )
        coEvery { repository.sendMessage(chatId, "peer-1", "hello p2p", null) } returns kotlin.Result.success(Unit)
        postOriginalMessageNotification(chatId)
        assertEquals(1, shadowNotificationManager().size())

        // Channel lookup throws (as on some OEM builds) while every other
        // NotificationManager call still delegates to the real manager.
        // getSystemService(Class) is final in Context, so the context is
        // mocked rather than wrapped.
        val realManager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        val failingManager = spyk(realManager)
        every { failingManager.activeNotifications } throws SecurityException("lookup denied")
        val lookupContext = mockk<Context>(relaxed = true)
        every { lookupContext.applicationContext } returns app
        every { lookupContext.getSystemService(android.app.NotificationManager::class.java) } returns failingManager
        every { lookupContext.getSystemService(Context.NOTIFICATION_SERVICE) } returns failingManager
        every { lookupContext.getString(any<Int>()) } answers { context.getString(firstArg<Int>()) }

        val successSink = mutableListOf<String?>()
        receiver.successNotificationSink = { _, text -> successSink += text }

        val intent = buildValidReplyIntent(chatId = chatId, text = "hello p2p")
        receiver.onReceive(lookupContext, intent)
        testScheduler.advanceUntilIdle()

        assertEquals(
            "lookup failure must still cancel the original so its spinner state clears",
            0,
            shadowNotificationManager().size()
        )
        assertTrue("success sink must not fire when nothing was posted", successSink.isEmpty())
        coVerify(exactly = 1) { repository.sendMessage(chatId, "peer-1", "hello p2p", null) }

        assertTrue(
            "toast must not appear before the main looper runs",
            org.robolectric.shadows.ShadowToast.getTextOfLatestToast().isNullOrEmpty()
        )
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(
            context.getString(R.string.notification_reply_sent_toast),
            org.robolectric.shadows.ShadowToast.getTextOfLatestToast()
        )
    }

    @Test
    fun `retry success after failure finalizes the error notification as reply sent`() {
        val chatId = "retry-success-finalizes"
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns true
        coEvery { chatDao.getChatById(chatId) } returns ChatEntity(
            peerId = chatId,
            peerName = "peer-1",
            lastMessage = null,
            lastTimestamp = 0L
        )
        coEvery { repository.sendMessage(chatId, "peer-1", "hello p2p", null) } returns
            kotlin.Result.failure<Unit>(java.io.IOException("send failed")) andThen kotlin.Result.success(Unit)
        postOriginalMessageNotification(chatId)
        assertEquals(1, shadowNotificationManager().size())

        val intent = buildValidReplyIntent(chatId = chatId, text = "hello p2p")
        receiver.onReceive(context, intent)
        testScheduler.runCurrent()

        // Immediate failure: the error, not the original, is the one notification.
        var shadow = shadowNotificationManager()
        assertEquals(1, shadow.size())
        var current = shadow.getNotification(NotificationHelper.messageNotificationId(chatId))
        assertNotNull(current)
        assertEquals(
            context.getString(R.string.notification_reply_failed_title),
            checkNotNull(current).extras.getString(Notification.EXTRA_TITLE)
        )

        // Advance past the first backoff (1s); the retry now succeeds.
        testScheduler.advanceTimeBy(1001)
        testScheduler.runCurrent()

        shadow = shadowNotificationManager()
        assertEquals("retry success must leave exactly one final notification", 1, shadow.size())
        current = shadow.getNotification(NotificationHelper.messageNotificationId(chatId))
        assertNotNull(current)
        val finalNotification = checkNotNull(current)
        assertEquals(
            context.getString(R.string.notification_reply_sent_title),
            finalNotification.extras.getString(Notification.EXTRA_TITLE)
        )
        assertTrue(
            "final notification must carry no RemoteInput action",
            finalNotification.actions.isNullOrEmpty() || finalNotification.actions.all { it.remoteInputs.isNullOrEmpty() }
        )
        coVerify(exactly = 2) { repository.sendMessage(chatId, "peer-1", "hello p2p", null) }
    }

    @Test
    fun `failed reply replaces original message notification with error and retry`() {
        val chatId = "failure-replaces-original"
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns true
        coEvery { chatDao.getChatById(chatId) } returns ChatEntity(
            peerId = chatId,
            peerName = "peer-1",
            lastMessage = null,
            lastTimestamp = 0L
        )
        coEvery { repository.sendMessage(chatId, "peer-1", "hello p2p", null) } returns kotlin.Result.failure(
            java.io.IOException("send failed")
        )
        postOriginalMessageNotification(chatId)
        assertEquals(1, shadowNotificationManager().size())

        val intent = buildValidReplyIntent(chatId = chatId, text = "hello p2p")
        receiver.onReceive(context, intent)
        testScheduler.advanceUntilIdle()

        val shadow = shadowNotificationManager()
        assertEquals(
            "exactly one notification must remain: the error replacing the original, not a second beside it",
            1,
            shadow.size()
        )
        val updated = shadow.getNotification(NotificationHelper.messageNotificationId(chatId))
        assertNotNull("error notification must be posted at the original notification id", updated)
        val finalNotification = checkNotNull(updated)
        assertEquals(
            context.getString(R.string.notification_reply_failed_title),
            finalNotification.extras.getString(Notification.EXTRA_TITLE)
        )
        assertTrue(
            "error notification must carry no RemoteInput action, so Android clears the reply spinner",
            finalNotification.actions.isNullOrEmpty() || finalNotification.actions.all { it.remoteInputs.isNullOrEmpty() }
        )
        assertTrue(
            "error notification must keep the retry action",
            finalNotification.actions?.any {
                it.title?.toString() == context.getString(R.string.notification_action_retry) &&
                    it.remoteInputs.isNullOrEmpty()
            } == true
        )
    }

    @Test
    fun `successful reply replacement keeps the original silent channel and alerts only once`() {
        val chatId = "success-keeps-silent-channel"
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns true
        coEvery { chatDao.getChatById(chatId) } returns ChatEntity(
            peerId = chatId,
            peerName = "peer-1",
            lastMessage = null,
            lastTimestamp = 0L
        )
        coEvery { repository.sendMessage(chatId, "peer-1", "hello p2p", null) } returns kotlin.Result.success(Unit)
        postOriginalMessageNotification(chatId, NotificationHelper.CHANNEL_ID_MESSAGES_SILENT)

        val intent = buildValidReplyIntent(chatId = chatId, text = "hello p2p")
        receiver.onReceive(context, intent)
        testScheduler.advanceUntilIdle()

        val shadow = shadowNotificationManager()
        assertEquals(1, shadow.size())
        val updated = shadow.getNotification(NotificationHelper.messageNotificationId(chatId))
        assertNotNull(updated)
        val finalNotification = checkNotNull(updated)
        assertEquals(
            "replacement must reuse the channel the original was posted on",
            NotificationHelper.CHANNEL_ID_MESSAGES_SILENT,
            finalNotification.channelId
        )
        assertTrue(
            "replacement must not re-alert",
            finalNotification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0
        )
    }

    @Test
    fun `success post failure cancels original and does not fire success sink`() {
        val chatId = "success-post-throws"
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns true
        coEvery { chatDao.getChatById(chatId) } returns ChatEntity(
            peerId = chatId,
            peerName = "peer-1",
            lastMessage = null,
            lastTimestamp = 0L
        )
        coEvery { repository.sendMessage(chatId, "peer-1", "hello p2p", null) } returns kotlin.Result.success(Unit)
        postOriginalMessageNotification(chatId)
        assertEquals(1, shadowNotificationManager().size())

        val successSink = mutableListOf<String?>()
        receiver.successNotificationSink = { _, text -> successSink += text }
        installThrowingNotificationManager()

        val intent = buildValidReplyIntent(chatId = chatId, text = "hello p2p")
        receiver.onReceive(context, intent)
        testScheduler.advanceUntilIdle()

        assertEquals(
            "original must be cancelled and no second notification posted when the replacement throws",
            0,
            shadowNotificationManager().size()
        )
        assertTrue("success sink must not fire when nothing was posted", successSink.isEmpty())
        coVerify(exactly = 1) { repository.sendMessage(chatId, "peer-1", "hello p2p", null) }

        // The fallback Toast is dispatched on the main looper: it only
        // appears once that looper runs.
        assertTrue(
            "toast must not appear before the main looper runs",
            org.robolectric.shadows.ShadowToast.getTextOfLatestToast().isNullOrEmpty()
        )
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(
            context.getString(R.string.notification_reply_sent_toast),
            org.robolectric.shadows.ShadowToast.getTextOfLatestToast()
        )
    }

    @Test
    fun `throwing success toast does not resend the reply or schedule a retry`() {
        val chatId = "success-toast-throws"
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns true
        coEvery { chatDao.getChatById(chatId) } returns ChatEntity(
            peerId = chatId,
            peerName = "peer-1",
            lastMessage = null,
            lastTimestamp = 0L
        )
        coEvery { repository.sendMessage(chatId, "peer-1", "hello p2p", null) } returns kotlin.Result.success(Unit)
        postOriginalMessageNotification(chatId)
        assertEquals(1, shadowNotificationManager().size())

        val successSink = mutableListOf<String?>()
        receiver.successNotificationSink = { _, text -> successSink += text }
        val errorSink = mutableListOf<String?>()
        receiver.errorNotificationSink = { _, text -> errorSink += text }
        installThrowingNotificationManager()
        // Simulate the looper-less Toast failure (Dispatchers.IO has no
        // Looper): makeText throws wherever it is called from.
        mockkStatic(Toast::class)
        every { Toast.makeText(any<Context>(), any<CharSequence>(), any<Int>()) } throws
            IllegalStateException("Can't toast on a thread that has not called Looper.prepare()")

        val intent = buildValidReplyIntent(chatId = chatId, text = "hello p2p")
        receiver.onReceive(context, intent)
        testScheduler.advanceUntilIdle()
        assertTrue(
            "toast must not appear before the main looper runs",
            org.robolectric.shadows.ShadowToast.getTextOfLatestToast().isNullOrEmpty()
        )
        // Run the dispatched Toast runnable; its failure must be swallowed.
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()

        verify(atLeast = 1) { Toast.makeText(any<Context>(), any<CharSequence>(), any<Int>()) }
        assertEquals(
            "original must still be cancelled when the fallback Toast throws",
            0,
            shadowNotificationManager().size()
        )
        assertTrue("success sink must not fire when nothing was posted", successSink.isEmpty())
        assertTrue("a delivered reply must never be reported as a send failure", errorSink.isEmpty())
        coVerify(exactly = 1) { repository.sendMessage(chatId, "peer-1", "hello p2p", null) }
    }

    @Test
    fun `error post failure cancels original and does not fire error sink`() {
        val chatId = "error-post-throws"
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns true
        coEvery { chatDao.getChatById(chatId) } returns ChatEntity(
            peerId = chatId,
            peerName = "peer-1",
            lastMessage = null,
            lastTimestamp = 0L
        )
        coEvery { repository.sendMessage(chatId, "peer-1", "hello p2p", null) } returns kotlin.Result.failure(
            java.io.IOException("send failed")
        )
        postOriginalMessageNotification(chatId)
        assertEquals(1, shadowNotificationManager().size())

        val errorSink = mutableListOf<String?>()
        receiver.errorNotificationSink = { _, text -> errorSink += text }
        installThrowingNotificationManager()

        val intent = buildValidReplyIntent(chatId = chatId, text = "hello p2p")
        receiver.onReceive(context, intent)
        testScheduler.advanceUntilIdle()

        assertEquals(
            "original must be cancelled and no second notification posted when the error post throws",
            0,
            shadowNotificationManager().size()
        )
        assertTrue("error sink must not fire when the error notification was not posted", errorSink.isEmpty())
        // The error Toast is dispatched on the main looper (the failing
        // paths run on Dispatchers.IO, which has no Looper): it only
        // appears once that looper runs.
        assertTrue(
            "toast must not appear before the main looper runs",
            org.robolectric.shadows.ShadowToast.getTextOfLatestToast().isNullOrEmpty()
        )
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(
            "the failure must still be visible as a Toast after cancelling the original",
            context.getString(R.string.error_reply_network),
            org.robolectric.shadows.ShadowToast.getTextOfLatestToast()
        )
    }

    @Test
    fun `repository failure shows error notification`() {
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns true
        coEvery { chatDao.getChatById("c1") } returns ChatEntity(
            peerId = "c1",
            peerName = "peer-1",
            lastMessage = null,
            lastTimestamp = 0L
        )
        coEvery { repository.sendMessage("c1", "peer-1", "hello p2p", null) } returns kotlin.Result.failure(
            java.io.IOException("send failed")
        )

        val last = mutableListOf<String?>()
        receiver.errorNotificationSink = { _, text -> last += text }
        val intent = buildValidReplyIntent(chatId = "c1", text = "hello p2p")
        receiver.onReceive(context, intent)
        testScheduler.advanceUntilIdle()
        assertEquals(context.getString(R.string.error_reply_network), last.last())
    }

    @Test
    fun `repository pending key failure shows key pending error`() {
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns true
        coEvery { chatDao.getChatById("c1") } returns ChatEntity(
            peerId = "c1",
            peerName = "peer-1",
            lastMessage = null,
            lastTimestamp = 0L
        )
        coEvery { repository.sendMessage("c1", "peer-1", "hello p2p", null) } returns kotlin.Result.failure(
            PeerPublicKeyUnavailableException("peer-1")
        )

        val last = mutableListOf<String?>()
        receiver.errorNotificationSink = { _, text -> last += text }
        val intent = buildValidReplyIntent(chatId = "c1", text = "hello p2p")
        receiver.onReceive(context, intent)
        testScheduler.advanceUntilIdle()
        assertEquals(context.getString(R.string.error_encryption_key_pending), last.last())
    }

    @Test
    fun `repository plain crypto failure shows generic send failed error`() {
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns true
        coEvery { chatDao.getChatById("c1") } returns ChatEntity(
            peerId = "c1",
            peerName = "peer-1",
            lastMessage = null,
            lastTimestamp = 0L
        )
        coEvery { repository.sendMessage("c1", "peer-1", "hello p2p", null) } returns kotlin.Result.failure(
            CryptoException("Failed to encrypt message for peer peer-1")
        )

        val last = mutableListOf<String?>()
        receiver.errorNotificationSink = { _, text -> last += text }
        val intent = buildValidReplyIntent(chatId = "c1", text = "hello p2p")
        receiver.onReceive(context, intent)
        testScheduler.advanceUntilIdle()
        assertEquals(context.getString(R.string.error_reply_send_failed), last.last())
    }

    @Test
    fun `repository thrown plain crypto failure shows generic unknown error`() {
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns true
        coEvery { chatDao.getChatById("c1") } returns ChatEntity(
            peerId = "c1",
            peerName = "peer-1",
            lastMessage = null,
            lastTimestamp = 0L
        )
        coEvery { repository.sendMessage("c1", "peer-1", "hello p2p", null) } throws
            CryptoException("Failed to encrypt message for peer peer-1")

        val last = mutableListOf<String?>()
        receiver.errorNotificationSink = { _, text -> last += text }
        val intent = buildValidReplyIntent(chatId = "c1", text = "hello p2p")
        receiver.onReceive(context, intent)
        testScheduler.advanceUntilIdle()
        assertEquals(context.getString(R.string.error_reply_unknown), last.last())
    }

    @Test
    fun `chat not found shows chat not found error`() {
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns true
        coEvery { chatDao.getChatById("missing") } returns null

        val last = mutableListOf<String?>()
        receiver.errorNotificationSink = { _, text -> last += text }
        val intent = buildValidReplyIntent(chatId = "missing", text = "hello")
        receiver.onReceive(context, intent)
        testScheduler.advanceUntilIdle()
        assertEquals(context.getString(R.string.error_reply_chat_not_found), last.last())
    }

    @Test
    fun `timed out chat lookup is a retryable unknown error, not chat not found`() {
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns true
        val chatId = "slow-lookup"
        val entity = ChatEntity(
            peerId = chatId,
            peerName = "peer-1",
            lastMessage = null,
            lastTimestamp = 0L
        )
        // First lookup overruns the 2s bound (cancelled by withTimeout);
        // the retry lookup answers immediately.
        var attempts = 0
        coEvery { chatDao.getChatById(chatId) } coAnswers {
            attempts++
            if (attempts == 1) delay(5_000)
            entity
        }
        coEvery { repository.sendMessage(chatId, "peer-1", "hello p2p", null) } returns kotlin.Result.success(Unit)

        val errors = mutableListOf<String?>()
        receiver.errorNotificationSink = { _, text -> errors += text }

        val intent = buildValidReplyIntent(chatId = chatId, text = "hello p2p")
        receiver.onReceive(context, intent)
        testScheduler.runCurrent()
        // Cross the 2s lookup bound without letting the retry fire yet.
        testScheduler.advanceTimeBy(2001)
        testScheduler.runCurrent()

        assertEquals(
            "a timed-out lookup must not be reported as chat not found",
            listOf(context.getString(R.string.error_reply_unknown)),
            errors
        )
        coVerify(exactly = 0) { repository.sendMessage(chatId, "peer-1", "hello p2p", null) }

        // The scheduled retry (1s backoff) re-reads the chat and sends.
        testScheduler.advanceTimeBy(1001)
        testScheduler.advanceUntilIdle()
        coVerify(exactly = 1) { repository.sendMessage(chatId, "peer-1", "hello p2p", null) }
        assertEquals(2, attempts)
    }

    @Test
    fun `rate limited chat shows rate limited error`() {
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns true

        val last = mutableListOf<String?>()
        receiver.errorNotificationSink = { _, text -> last += text }
        val uniqueId = "rate-limited-${java.util.UUID.randomUUID()}"
        val intent = buildValidReplyIntent(chatId = uniqueId, text = "hello")
        repeat(ReplyReceiver.MAX_REPLIES_PER_MINUTE + 1) {
            receiver.onReceive(context, intent)
            testScheduler.advanceUntilIdle()
        }
        assertEquals(context.getString(R.string.error_reply_rate_limited), last.last())
    }

    @Test
    fun `non MeshifyApp application context shows unknown error`() {
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns true
        val realBase = ApplicationProvider.getApplicationContext<Context>()
        val fakeApp = mockk<Context>(relaxed = true)
        val badContext = object : android.content.ContextWrapper(realBase) {
            override fun getApplicationContext(): Context = fakeApp
        }

        val last = mutableListOf<String?>()
        receiver.errorNotificationSink = { _, text -> last += text }
        val intent = buildValidReplyIntent(chatId = "c1", text = "hello")
        receiver.onReceive(badContext, intent)
        testScheduler.advanceUntilIdle()
        assertEquals(context.getString(R.string.error_reply_unknown), last.last())
    }

    @Test
    fun `reply text sanitized to empty shows invalid content error`() {
        every { notificationHelper.verifyReplySignature(any(), any(), any()) } returns true
        val intent = buildValidReplyIntent(chatId = "c1", text = "\u0000\u001F\u007F")
        val last = mutableListOf<String?>()
        receiver.errorNotificationSink = { _, text -> last += text }
        receiver.onReceive(context, intent)
        testScheduler.advanceUntilIdle()
        assertEquals(context.getString(R.string.error_reply_invalid_content), last.last())
    }
}
