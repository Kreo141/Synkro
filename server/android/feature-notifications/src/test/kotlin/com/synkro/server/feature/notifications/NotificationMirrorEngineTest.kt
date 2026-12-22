package com.synkro.server.feature.notifications

import com.synkro.server.core.events.InMemorySynkroEventBus
import com.synkro.server.core.events.contract.WsEventTypes
import com.synkro.server.core.privileges.InMemoryOwnerMasterSwitchesStore
import com.synkro.server.core.privileges.OwnerSwitchesSnapshot
import com.synkro.server.core.privileges.PermissionProbe
import com.synkro.server.core.privileges.PermissionSnapshot
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.NotificationAction
import com.synkro.server.core.server.contract.NotificationActionRequest
import com.synkro.server.core.server.contract.NotificationItem
import com.synkro.server.core.server.contract.NotificationRemovedEvent
import com.synkro.server.core.server.contract.NotificationRemovedReason
import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.http.SynkroApiException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.decodeFromJsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pure-JVM unit tests for `:feature-notifications` (Task S-12):
 * - Owner switch & NotificationListenerService permission enforcement
 * - Live WS events (`notification.posted`, `notification.updated`, `notification.removed`)
 * - Dismiss / Dismiss All / non-clearable conflict (`409 NOTIFICATION_NOT_CLEARABLE`)
 * - RemoteInput reply & action validation (`422 NOTIFICATION_ACTION_UNSUPPORTED`)
 * - Bounded PNG icon cache & ETag determinism
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NotificationMirrorEngineTest {

    private fun sampleItem(
        key: String = "0|org.thoughtcrime.securesms|42|null|10234",
        isClearable: Boolean = true,
        isOngoing: Boolean = false,
        isRedactedSensitive: Boolean = false,
    ): NotificationItem = NotificationItem(
        key = key,
        packageName = "org.thoughtcrime.securesms",
        appName = "Signal",
        title = "Alex",
        text = "Are we still on for 7 PM?",
        postedAt = "2026-12-10T10:19:45.000Z",
        isClearable = isClearable,
        isOngoing = isOngoing,
        isRedactedSensitive = isRedactedSensitive,
        actions = listOf(
            NotificationAction("reply_0", "Reply", supportsReply = true, replyPlaceholder = "Message Alex"),
            NotificationAction("action_1", "Mark as read", supportsReply = false, replyPlaceholder = null),
        ),
    )

    @Test
    fun ownerSwitchDisabled_returns403FeatureDisabledByOwner() = runTest {
        val switches = InMemoryOwnerMasterSwitchesStore(OwnerSwitchesSnapshot(notifications = false))
        val perms = PermissionProbe { PermissionSnapshot(notificationListenerEnabled = true) }
        val engine = NotificationMirrorEngine(
            ownerSwitches = switches,
            permissionProbe = perms,
            eventBus = InMemorySynkroEventBus(),
            iconCache = AppIconCache(loader = { null }),
            bridgeProvider = { null },
        )

        try {
            engine.listNotifications(includeOngoing = true)
            fail("Expected FEATURE_DISABLED_BY_OWNER")
        } catch (ex: SynkroApiException) {
            assertEquals(HttpStatusCode.Forbidden, ex.httpStatus)
            assertEquals(ErrorCodes.FEATURE_DISABLED_BY_OWNER, ex.code)
        }
    }

    @Test
    fun listenerPermissionMissing_returns403PermissionDenied() = runTest {
        val switches = InMemoryOwnerMasterSwitchesStore(OwnerSwitchesSnapshot(notifications = true))
        val perms = PermissionProbe { PermissionSnapshot(apiLevel = 35, notificationListenerEnabled = false) }
        val engine = NotificationMirrorEngine(
            ownerSwitches = switches,
            permissionProbe = perms,
            eventBus = InMemorySynkroEventBus(),
            iconCache = AppIconCache(loader = { null }),
            bridgeProvider = { null },
        )

        try {
            engine.listNotifications(includeOngoing = true)
            fail("Expected PERMISSION_DENIED")
        } catch (ex: SynkroApiException) {
            assertEquals(HttpStatusCode.Forbidden, ex.httpStatus)
            assertEquals(ErrorCodes.PERMISSION_DENIED, ex.code)
        }
    }

    @Test
    fun postedUpdatedRemoved_emitsCanonicalWsEventsAndMarksRemoteDismiss() = runTest {
        val eventBus = InMemorySynkroEventBus()
        val events = mutableListOf<com.synkro.server.core.events.contract.WsEnvelope>()
        backgroundScope.launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) {
            eventBus.events.collect { events.add(it.envelope) }
        }
        val canceled = mutableListOf<String>()
        val bridge = object : NotificationPlatformBridge {
            override fun cancelNotification(key: String) {
                canceled.add(key)
            }

            override fun cancelAllClearable(keys: List<String>) {
                canceled.addAll(keys)
            }

            override fun invokeAction(key: String, actionId: String, replyText: String?) = Unit
        }
        val engine = NotificationMirrorEngine(
            ownerSwitches = InMemoryOwnerMasterSwitchesStore(OwnerSwitchesSnapshot(notifications = true)),
            permissionProbe = PermissionProbe { PermissionSnapshot(notificationListenerEnabled = true) },
            eventBus = eventBus,
            iconCache = AppIconCache(loader = { null }),
            bridgeProvider = { bridge },
        )

        val item = sampleItem()
        engine.onNotificationPosted(item)
        engine.onNotificationPosted(item.copy(text = "Updated message"))

        engine.dismissNotification(item.key)
        assertEquals(listOf(item.key), canceled)

        // Simulate Android callback after our remote cancel
        engine.onNotificationRemoved(item.key, NotificationRemovedReason.USER_DISMISSED)

        assertEquals(3, events.size)
        assertEquals(WsEventTypes.NOTIFICATION_POSTED, events[0].type)
        assertEquals(WsEventTypes.NOTIFICATION_UPDATED, events[1].type)
        assertEquals(WsEventTypes.NOTIFICATION_REMOVED, events[2].type)

        val removedPayload = SynkroJson.instance.decodeFromJsonElement<NotificationRemovedEvent>(events[2].payload)
        assertEquals(NotificationRemovedReason.REMOTE_DISMISSED, removedPayload.reason)
    }

    @Test
    fun dismissNonClearable_returns409Conflict_andRemoteInputValidatesPayload() = runTest {
        val invoked = mutableListOf<Triple<String, String, String?>>()
        val bridge = object : NotificationPlatformBridge {
            override fun cancelNotification(key: String) = Unit
            override fun cancelAllClearable(keys: List<String>) = Unit
            override fun invokeAction(key: String, actionId: String, replyText: String?) {
                invoked.add(Triple(key, actionId, replyText))
            }
        }
        val engine = NotificationMirrorEngine(
            ownerSwitches = InMemoryOwnerMasterSwitchesStore(OwnerSwitchesSnapshot(notifications = true)),
            permissionProbe = PermissionProbe { PermissionSnapshot(notificationListenerEnabled = true) },
            eventBus = InMemorySynkroEventBus(),
            iconCache = AppIconCache(loader = { null }),
            bridgeProvider = { bridge },
        )

        val ongoing = sampleItem(key = "ongoing_1", isClearable = false, isOngoing = true)
        engine.syncSnapshot(listOf(ongoing))

        // 409 NOTIFICATION_NOT_CLEARABLE
        try {
            engine.dismissNotification(ongoing.key)
            fail("Expected NOTIFICATION_NOT_CLEARABLE")
        } catch (ex: SynkroApiException) {
            assertEquals(HttpStatusCode.Conflict, ex.httpStatus)
            assertEquals(ErrorCodes.NOTIFICATION_NOT_CLEARABLE, ex.code)
        }

        // Blank reply_text on reply action -> 422
        try {
            engine.invokeAction(ongoing.key, "reply_0", NotificationActionRequest(replyText = "  "))
            fail("Expected NOTIFICATION_ACTION_UNSUPPORTED")
        } catch (ex: SynkroApiException) {
            assertEquals(HttpStatusCode.UnprocessableEntity, ex.httpStatus)
            assertEquals(ErrorCodes.NOTIFICATION_ACTION_UNSUPPORTED, ex.code)
        }

        // Non-null reply_text on non-reply action -> 422
        try {
            engine.invokeAction(ongoing.key, "action_1", NotificationActionRequest(replyText = "hi"))
            fail("Expected NOTIFICATION_ACTION_UNSUPPORTED")
        } catch (ex: SynkroApiException) {
            assertEquals(HttpStatusCode.UnprocessableEntity, ex.httpStatus)
            assertEquals(ErrorCodes.NOTIFICATION_ACTION_UNSUPPORTED, ex.code)
        }

        // Valid RemoteInput reply succeeds
        engine.invokeAction(ongoing.key, "reply_0", NotificationActionRequest(replyText = "Yes, 7 PM works!"))
        assertEquals(listOf(Triple(ongoing.key, "reply_0", "Yes, 7 PM works!")), invoked)
    }

    @Test
    fun appIconCache_cachesDeterministicEtagAndEvictsLru() {
        var loadCalls = 0
        val cache = AppIconCache(
            loader = { pkg ->
                loadCalls++
                if (pkg == "missing") null else pkg.toByteArray()
            },
            maxEntries = 2,
        )

        val first = cache.getOrLoad("com.app.a")
        val second = cache.getOrLoad("com.app.a")
        assertNotNull(first)
        assertEquals(first, second)
        assertEquals(1, loadCalls)
        assertNull(cache.getOrLoad("missing"))

        cache.getOrLoad("com.app.b")
        cache.getOrLoad("com.app.c") // evicts com.app.a
        cache.getOrLoad("com.app.a") // reloads
        assertEquals(5, loadCalls)
    }
}
