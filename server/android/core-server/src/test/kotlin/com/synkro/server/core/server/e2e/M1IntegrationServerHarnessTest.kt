package com.synkro.server.core.server.e2e

import com.synkro.server.core.server.contract.SynkroJson
import com.synkro.server.core.server.tls.SpkiFingerprint
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedTrustManager

/**
 * Self-test verifying the M1 E2E server harness boots real TLS 1.3 + Ktor CIO,
 * writes the atomic ready file with canonical QR URI, and serves every /control endpoint.
 */
class M1IntegrationServerHarnessTest {
    private val json = SynkroJson.instance

    @Test
    fun `harness writes atomic ready file and handles all control endpoints`(@TempDir tempDir: Path) {
        val readyFile = tempDir.resolve("ready.json")
        val harness = M1IntegrationServerHarness(
            readyFile = readyFile,
            requestedTlsPort = 0,
            requestedControlPort = 0,
        )

        runBlocking { harness.start() }
        try {
            assertTrue(Files.isRegularFile(readyFile))
            val readyObj = json.parseToJsonElement(Files.readString(readyFile)).jsonObject
            assertEquals("127.0.0.1", readyObj["host"]!!.jsonPrimitive.content)
            assertEquals(harness.boundTlsPort, readyObj["port"]!!.jsonPrimitive.int)
            assertEquals(harness.boundControlPort, readyObj["control_port"]!!.jsonPrimitive.int)
            assertEquals("dev_e2e_m1_01", readyObj["device_id"]!!.jsonPrimitive.content)
            assertEquals("Synkro E2E Pixel", readyObj["device_name"]!!.jsonPrimitive.content)
            val spki = readyObj["spki_sha256"]!!.jsonPrimitive.content
            assertTrue(SpkiFingerprint.isValidFormat(spki))
            val qrUri = readyObj["qr_uri"]!!.jsonPrimitive.content
            assertTrue(qrUri.startsWith("synkro://pair?v=1&host=127.0.0.1&port=${harness.boundTlsPort}&code="))
            assertTrue(qrUri.endsWith("&name=Synkro%20E2E%20Pixel"))

            // 0. Live TLS 1.3 HTTPS GET /api/v1/health over real SynkroHttpServer socket
            val trustAll = arrayOf<TrustManager>(
                object : X509ExtendedTrustManager() {
                    override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) = Unit
                    override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) = Unit
                    override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?, socket: Socket?) = Unit
                    override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?, socket: Socket?) = Unit
                    override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?, engine: SSLEngine?) = Unit
                    override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?, engine: SSLEngine?) = Unit
                    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                },
            )
            val sslContext = SSLContext.getInstance("TLSv1.3").apply {
                init(null, trustAll, SecureRandom())
            }
            val tlsClient = HttpClient.newBuilder()
                .sslContext(sslContext)
                .version(HttpClient.Version.HTTP_1_1)
                .build()
            val healthResp = tlsClient.send(
                HttpRequest.newBuilder(URI.create("https://127.0.0.1:${harness.boundTlsPort}/api/v1/health"))
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, healthResp.statusCode())
            val healthObj = json.parseToJsonElement(healthResp.body()).jsonObject
            assertEquals("ok", healthObj["status"]!!.jsonPrimitive.content)
            assertEquals("dev_e2e_m1_01", healthObj["device_id"]!!.jsonPrimitive.content)

            val client = HttpClient.newHttpClient()
            val base = "http://127.0.0.1:${harness.boundControlPort}"

            fun post(path: String): HttpResponse<String> = client.send(
                HttpRequest.newBuilder(URI.create("$base$path"))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )

            // 1. open-pairing
            val openResp = post("/control/open-pairing")
            assertEquals(200, openResp.statusCode())
            val openObj = json.parseToJsonElement(openResp.body()).jsonObject
            assertEquals(8, openObj["pairing_code"]!!.jsonPrimitive.content.length)

            // 2. set-approval
            val denyResp = post("/control/set-approval?decision=denied")
            assertEquals(200, denyResp.statusCode())
            assertEquals("denied", json.parseToJsonElement(denyResp.body()).jsonObject["decision"]!!.jsonPrimitive.content)

            // 3. emit-capability-changed
            val capResp = post("/control/emit-capability-changed?shizuku_active=false")
            assertEquals(200, capResp.statusCode())
            val capObj = json.parseToJsonElement(capResp.body()).jsonObject
            assertEquals(1L, capObj["seq"]!!.jsonPrimitive.long)
            assertFalse(capObj["shizuku_active"]!!.jsonPrimitive.boolean)

            // 4. emit-burst
            val burstResp = post("/control/emit-burst?count=5")
            assertEquals(200, burstResp.statusCode())
            val burstObj = json.parseToJsonElement(burstResp.body()).jsonObject
            assertEquals(2L, burstObj["first_seq"]!!.jsonPrimitive.long)
            assertEquals(6L, burstObj["last_seq"]!!.jsonPrimitive.long)
            assertEquals(5, burstObj["count"]!!.jsonPrimitive.int)

            // 5. drop-ws & kill-switch
            val dropResp = post("/control/drop-ws")
            assertEquals(200, dropResp.statusCode())
            assertEquals(0, json.parseToJsonElement(dropResp.body()).jsonObject["dropped"]!!.jsonPrimitive.int)

            val killResp = post("/control/kill-switch")
            assertEquals(200, killResp.statusCode())
            assertEquals("ok", json.parseToJsonElement(killResp.body()).jsonObject["status"]!!.jsonPrimitive.content)

            // 6. shutdown
            val shutdownResp = post("/control/shutdown")
            assertEquals(200, shutdownResp.statusCode())
            assertEquals("shutting_down", json.parseToJsonElement(shutdownResp.body()).jsonObject["status"]!!.jsonPrimitive.content)
        } finally {
            harness.stop()
        }
    }
}
