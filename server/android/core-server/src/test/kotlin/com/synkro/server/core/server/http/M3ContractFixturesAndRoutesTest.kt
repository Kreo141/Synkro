package com.synkro.server.core.server.http

import com.synkro.server.core.server.TestEd25519KeyPair
import com.synkro.server.core.server.contract.ActiveTransport
import com.synkro.server.core.server.contract.BatteryConfig
import com.synkro.server.core.server.contract.BatteryHealth
import com.synkro.server.core.server.contract.BatteryPlugSource
import com.synkro.server.core.server.contract.BatteryStatus
import com.synkro.server.core.server.contract.CellularInfo
import com.synkro.server.core.server.contract.CellularNetworkType
import com.synkro.server.core.server.contract.ClientOs
import com.synkro.server.core.server.contract.ConnectivityStatus
import com.synkro.server.core.server.contract.ErrorCodes
import com.synkro.server.core.server.contract.ErrorEnvelope
import com.synkro.server.core.server.contract.NotificationAction
import com.synkro.server.core.server.contract.NotificationActionRequest
import com.synkro.server.core.server.contract.NotificationItem
import com.synkro.server.core.server.contract.NotificationListResponse
import com.synkro.server.core.server.contract.NotificationRemovedEvent
import com.synkro.server.core.server.contract.NotificationRemovedReason
import com.synkro.server.core.server.contract.PairRequest
import com.synkro.server.core.server.contract.RadioToggleRequest
import com.synkro.server.core.server.contract.RadioType
import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.contract.SynkroPowerSaveConfig
import com.synkro.server.core.server.contract.TailscaleInfo
import com.synkro.server.core.server.contract.WifiInfo
import com.synkro.server.core.server.createTestServerHarness
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Pure-JVM contract fixture verification and Ktor route tests for Milestone 3
 * (`S-12` Notifications, `S-13` Battery, `S-14` Connectivity).
 */
class M3ContractFixturesAndRoutesTest {
    private val json = SynkroJson.instance

    private fun readFixture(relativePath: String): String {
        val candidates = buildList {
            System.getProperty("synkro.fixtures.dir")?.let { add(File(it)) }
            add(File("../../../shared/fixtures/json"))
            add(File("../../shared/fixtures/json"))
        }
        val baseDir = candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate shared/fixtures/json from candidates: $candidates")
        val file = File(baseDir, relativePath)
        require(file.isFile) { "Missing golden fixture: ${file.canonicalPath}" }
        return file.readText()
    }

    @Test
    fun `M3 valid golden fixtures deserialize, validate, and round-trip`() {
        val notifList = json.decodeFromString<NotificationListResponse>(readFixture("valid/notification-list.json"))
        assertEquals(1, notifList.items.size)
        assertEquals("Signal", notifList.items.first().appName)
        assertEquals(2, notifList.items.first().actions.size)
        assertTrue(notifList.items.first().actions.first().supportsReply)
        assertEquals(notifList, json.decodeFromString<NotificationListResponse>(json.encodeToString(notifList)))

        val notifRemoved = json.decodeFromString<NotificationRemovedEvent>(readFixture("valid/notification-removed.json"))
        assertEquals(NotificationRemovedReason.REMOTE_DISMISSED, notifRemoved.reason)
        assertEquals(notifRemoved, json.decodeFromString<NotificationRemovedEvent>(json.encodeToString(notifRemoved)))

        val batteryStatus = json.decodeFromString<BatteryStatus>(readFixture("valid/battery-status.json"))
        assertEquals(emptyList<String>(), batteryStatus.validate())
        assertEquals(78, batteryStatus.levelPercent)
        assertEquals(BatteryPlugSource.NONE, batteryStatus.plugSource)
        assertEquals(BatteryHealth.GOOD, batteryStatus.health)
        assertEquals(batteryStatus, json.decodeFromString<BatteryStatus>(json.encodeToString(batteryStatus)))

        val batteryConfig = json.decodeFromString<BatteryConfig>(readFixture("valid/battery-config.json"))
        assertEquals(emptyList<String>(), batteryConfig.validate())
        assertEquals(20, batteryConfig.lowThresholdPercent)
        assertEquals(10, batteryConfig.criticalThresholdPercent)
        assertEquals(15, batteryConfig.synkroPowerSave.capStreamFps)
        assertEquals(batteryConfig, json.decodeFromString<BatteryConfig>(json.encodeToString(batteryConfig)))

        val connectivity = json.decodeFromString<ConnectivityStatus>(readFixture("valid/connectivity-status.json"))
        assertTrue(connectivity.online)
        assertEquals(ActiveTransport.WIFI, connectivity.activeTransport)
        assertEquals("100.88.12.34", connectivity.tailscale.tailscaleIp)
        assertEquals(CellularNetworkType.FIVE_G, connectivity.cellular.networkType)
        assertEquals(connectivity, json.decodeFromString<ConnectivityStatus>(json.encodeToString(connectivity)))

        val radioToggle = json.decodeFromString<RadioToggleRequest>(readFixture("valid/connectivity-radio-toggle.json"))
        assertEquals(RadioType.WIFI, radioToggle.radio)
        assertTrue(radioToggle.enabled)
        assertFalse(radioToggle.force)
        assertEquals(radioToggle, json.decodeFromString<RadioToggleRequest>(json.encodeToString(radioToggle)))
    }

    @Test
    fun `M3 invalid golden fixtures fail validation or deserialization`() {
        val badBattery = json.decodeFromString<BatteryStatus>(readFixture("invalid/battery-level-out-of-range.json"))
        assertFalse(badBattery.validate().isEmpty())

        assertThrows(SerializationException::class.java) {
            json.decodeFromString<ConnectivityStatus>(readFixture("invalid/connectivity-bad-transport.json"))
        }

        assertThrows(SerializationException::class.java) {
            json.decodeFromString<NotificationItem>(readFixture("invalid/notification-missing-required.json"))
        }
    }

    @Test
    fun `notification, battery, and connectivity routes enforce auth, validation, ETag, and contracts`() = testApplication {
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val dismissedKeys = mutableListOf<String>()
        var dismissedAllCount = 0
        var lastActionInvocation: Triple<String, String, String?>? = null
        var storedBatteryConfig = BatteryConfig()

        val fakeNotifController = object : NotificationsController {
            override suspend fun listNotifications(includeOngoing: Boolean): NotificationListResponse {
                val items = listOf(
                    NotificationItem(
                        key = "0|com.example.chat|1|null|10001",
                        packageName = "com.example.chat",
                        appName = "Chat",
                        title = "Alex",
                        text = "Hello",
                        postedAt = "2026-12-10T10:20:00Z",
                        isClearable = true,
                        isOngoing = false,
                        actions = listOf(NotificationAction("reply_0", "Reply", true, "Message Alex")),
                    ),
                    NotificationItem(
                        key = "0|com.example.music|2|null|10002",
                        packageName = "com.example.music",
                        appName = "Music",
                        title = "Playing",
                        text = "Track 1",
                        postedAt = "2026-12-10T10:19:00Z",
                        isClearable = false,
                        isOngoing = true,
                        actions = emptyList(),
                    ),
                ).filter { includeOngoing || !it.isOngoing }
                return NotificationListResponse(items = items)
            }

            override suspend fun getAppIcon(packageName: String): NotificationIcon? =
                if (packageName == "com.example.chat") NotificationIcon(pngBytes, "\"abc123\"") else null

            override suspend fun dismissNotification(notificationKey: String) {
                dismissedKeys.add(notificationKey)
            }

            override suspend fun dismissAllNotifications() {
                dismissedAllCount++
            }

            override suspend fun invokeAction(
                notificationKey: String,
                actionId: String,
                request: NotificationActionRequest,
            ) {
                lastActionInvocation = Triple(notificationKey, actionId, request.replyText)
            }
        }

        val fakeBatteryController = object : BatteryController {
            override suspend fun getBatteryStatus(): BatteryStatus = BatteryStatus(
                levelPercent = 82,
                isCharging = true,
                plugSource = BatteryPlugSource.USB,
                health = BatteryHealth.GOOD,
                temperatureC = 32.5,
                voltageMv = 4200,
                powerSaveMode = false,
                updatedAt = "2026-12-10T10:20:00Z",
            )

            override suspend fun getBatteryConfig(): BatteryConfig = storedBatteryConfig

            override suspend fun updateBatteryConfig(config: BatteryConfig): BatteryConfig {
                storedBatteryConfig = config
                return config
            }
        }

        val fakeConnectivityController = object : ConnectivityController {
            override suspend fun getConnectivity(): ConnectivityStatus = ConnectivityStatus(
                online = true,
                activeTransport = ActiveTransport.WIFI,
                wifi = WifiInfo(connected = true, ssid = "LabWiFi", rssiDbm = -52, linkSpeedMbps = 866, localIp = "192.168.1.5"),
                cellular = CellularInfo(connected = true, networkType = CellularNetworkType.FIVE_G, carrierName = "Carrier", isMetered = true),
                tailscale = TailscaleInfo(vpnActive = true, tailscaleIp = "100.88.12.34", interfaceName = "tun0"),
                batteryOptimizationExempt = true,
                updatedAt = "2026-12-10T10:20:00Z",
            )

            override suspend fun toggleRadio(request: RadioToggleRequest): ConnectivityStatus = getConnectivity()
        }

        val harness = createTestServerHarness()
        val deps = harness.dependencies.copy(
            notificationsController = fakeNotifController,
            batteryController = fakeBatteryController,
            connectivityController = fakeConnectivityController,
        )
        application { configureSynkroServer(deps) }

        val clientKey = TestEd25519KeyPair()
        val window = harness.pairingService.openPairingWindow()
        val paired = harness.pairingService.completePairing(
            PairRequest(window.pairingCode, "ako-thinkpad", ClientOs.LINUX, clientKey.publicKeyB64Url),
        )
        val authHeader = "Bearer ${paired.accessToken}"

        // GET /notifications (include_ongoing=false)
        val listResp = client.get("/api/v1/notifications?include_ongoing=false") {
            header(HttpHeaders.Authorization, authHeader)
        }
        assertEquals(HttpStatusCode.OK, listResp.status)
        assertEquals(1, json.decodeFromString<NotificationListResponse>(listResp.bodyAsText()).items.size)

        // DELETE /notifications without confirm=true -> 400 VALIDATION_ERROR
        val badDismissAll = client.delete("/api/v1/notifications") {
            header(HttpHeaders.Authorization, authHeader)
        }
        assertEquals(HttpStatusCode.BadRequest, badDismissAll.status)
        assertEquals(ErrorCodes.VALIDATION_ERROR, json.decodeFromString<ErrorEnvelope>(badDismissAll.bodyAsText()).error.code)

        // DELETE /notifications?confirm=true -> 204
        val okDismissAll = client.delete("/api/v1/notifications?confirm=true") {
            header(HttpHeaders.Authorization, authHeader)
        }
        assertEquals(HttpStatusCode.NoContent, okDismissAll.status)
        assertEquals(1, dismissedAllCount)

        // GET /notifications/icons/{pkg} -> 200 PNG + ETag + 304 on If-None-Match + 404 when missing
        val iconResp = client.get("/api/v1/notifications/icons/com.example.chat") {
            header(HttpHeaders.Authorization, authHeader)
        }
        assertEquals(HttpStatusCode.OK, iconResp.status)
        assertEquals("\"abc123\"", iconResp.headers[HttpHeaders.ETag])
        assertEquals("max-age=86400", iconResp.headers[HttpHeaders.CacheControl])
        assertArrayEquals(pngBytes, iconResp.bodyAsBytes())

        val notModResp = client.get("/api/v1/notifications/icons/com.example.chat") {
            header(HttpHeaders.Authorization, authHeader)
            header(HttpHeaders.IfNoneMatch, "\"abc123\"")
        }
        assertEquals(HttpStatusCode.NotModified, notModResp.status)

        val missingIcon = client.get("/api/v1/notifications/icons/com.missing.app") {
            header(HttpHeaders.Authorization, authHeader)
        }
        assertEquals(HttpStatusCode.NotFound, missingIcon.status)
        assertEquals(ErrorCodes.RESOURCE_NOT_FOUND, json.decodeFromString<ErrorEnvelope>(missingIcon.bodyAsText()).error.code)

        // POST /notifications/{key}/actions/{actionId} with reply_text
        val actionResp = client.post("/api/v1/notifications/key_1/actions/reply_0") {
            header(HttpHeaders.Authorization, authHeader)
            contentType(ContentType.Application.Json)
            setBody("""{"reply_text":"On my way!"}""")
        }
        assertEquals(HttpStatusCode.NoContent, actionResp.status)
        assertEquals(Triple("key_1", "reply_0", "On my way!"), lastActionInvocation)

        // DELETE /notifications/{key}
        val dismissOne = client.delete("/api/v1/notifications/key_1") {
            header(HttpHeaders.Authorization, authHeader)
        }
        assertEquals(HttpStatusCode.NoContent, dismissOne.status)
        assertEquals(listOf("key_1"), dismissedKeys)

        // GET /battery & PUT /battery/config validation
        val batResp = client.get("/api/v1/battery") {
            header(HttpHeaders.Authorization, authHeader)
        }
        assertEquals(HttpStatusCode.OK, batResp.status)
        assertEquals(82, json.decodeFromString<BatteryStatus>(batResp.bodyAsText()).levelPercent)

        val invalidConfigResp = client.put("/api/v1/battery/config") {
            header(HttpHeaders.Authorization, authHeader)
            contentType(ContentType.Application.Json)
            setBody(
                json.encodeToString(
                    BatteryConfig(
                        lowThresholdPercent = 15,
                        criticalThresholdPercent = 15, // violates critical < low
                    ),
                ),
            )
        }
        assertEquals(HttpStatusCode.BadRequest, invalidConfigResp.status)
        assertEquals(ErrorCodes.VALIDATION_ERROR, json.decodeFromString<ErrorEnvelope>(invalidConfigResp.bodyAsText()).error.code)

        val validConfig = BatteryConfig(
            lowThresholdPercent = 25,
            criticalThresholdPercent = 12,
            highTempCelsius = 43.0,
            localNotificationEnabled = true,
            synkroPowerSave = SynkroPowerSaveConfig(enabled = true, capStreamFps = 15, capStreamMaxDimension = 720, pausePeriodicLocation = true),
        )
        val okConfigResp = client.put("/api/v1/battery/config") {
            header(HttpHeaders.Authorization, authHeader)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(validConfig))
        }
        assertEquals(HttpStatusCode.OK, okConfigResp.status)
        assertEquals(validConfig, json.decodeFromString<BatteryConfig>(okConfigResp.bodyAsText()))

        // GET /connectivity & POST /connectivity/radio
        val connResp = client.get("/api/v1/connectivity") {
            header(HttpHeaders.Authorization, authHeader)
        }
        assertEquals(HttpStatusCode.OK, connResp.status)
        assertEquals("100.88.12.34", json.decodeFromString<ConnectivityStatus>(connResp.bodyAsText()).tailscale.tailscaleIp)

        val radioResp = client.post("/api/v1/connectivity/radio") {
            header(HttpHeaders.Authorization, authHeader)
            contentType(ContentType.Application.Json)
            setBody("""{"radio":"wifi","enabled":true,"force":false}""")
        }
        assertEquals(HttpStatusCode.OK, radioResp.status)
    }
}
