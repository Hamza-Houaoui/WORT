package com.metrowin.launcher

import com.metrowin.launcher.data.MetroCatalog
import com.metrowin.launcher.data.MiniApps
import com.metrowin.launcher.data.QuickAction
import com.metrowin.launcher.kdeconnect.KdeCerts
import com.metrowin.launcher.kdeconnect.KdePacket
import com.metrowin.launcher.model.Glyph
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLSocket

class KdeConnectTest {
    @Test
    fun selfSignedCertPersistsAndHasExpectedCommonName() {
        val dir = Files.createTempDirectory("kdecert").toFile()
        try {
            val deviceId = "device_test_1234567890abcdef"
            val first = KdeCerts.loadOrCreate(dir, deviceId)
            assertEquals(deviceId, KdeCerts.commonNameOf(first.certificate))
            val second = KdeCerts.loadOrCreate(dir, deviceId)
            assertEquals(KdeCerts.sha256Hex(first.certificate), KdeCerts.sha256Hex(second.certificate))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun kdeConnectV7TlsRoleReversalMutualAuthLoopbackWorks() {
        val dirA = Files.createTempDirectory("kdeA").toFile()
        val dirB = Files.createTempDirectory("kdeB").toFile()
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        try {
            val certA = KdeCerts.loadOrCreate(dirA, "peer_a_1234567890abcdef12345678")
            val certB = KdeCerts.loadOrCreate(dirB, "peer_b_1234567890abcdef12345678")

            val serverObserved = AtomicReference<String>()
            val clientObserved = AtomicReference<String>()
            val serverMsg = AtomicReference<String>()
            val latch = CountDownLatch(1)

            // Peer B acts as inbound TCP server -> reads identity line -> TLS client (useClientMode = true)
            val inboundThread = Thread {
                server.accept().use { tcp ->
                    val idLine = KdePacket.readLineRaw(tcp.getInputStream())
                    val id = KdePacket.parseIdentity(JSONObject(idLine!!))!!
                    serverObserved.set(id.deviceId)

                    val ctx = KdeCerts.createSslContext(certB)
                    val ssl = ctx.socketFactory.createSocket(tcp, "127.0.0.1", tcp.port, true) as SSLSocket
                    ssl.useClientMode = true
                    ssl.startHandshake()

                    val reader = BufferedReader(InputStreamReader(ssl.inputStream, StandardCharsets.UTF_8))
                    val pkt = JSONObject(reader.readLine())
                    serverMsg.set(pkt.optString("type"))
                    latch.countDown()
                }
            }
            inboundThread.start()

            // Peer A acts as outbound TCP client -> sends identity line -> TLS server (useClientMode = false, needClientAuth = true)
            Socket(InetAddress.getLoopbackAddress(), server.localPort).use { tcp ->
                val out = tcp.getOutputStream()
                val identity = KdePacket.identityPacket("peer_a_1234567890abcdef12345678", "Phone", "phone", server.localPort)
                out.write((identity.toString() + "\n").toByteArray(StandardCharsets.UTF_8))
                out.flush()

                val ctx = KdeCerts.createSslContext(certA)
                val ssl = ctx.socketFactory.createSocket(tcp, "127.0.0.1", server.localPort, true) as SSLSocket
                ssl.useClientMode = false
                ssl.wantClientAuth = true
                ssl.needClientAuth = true
                ssl.startHandshake()

                val peerCert = ssl.session.peerCertificates.firstOrNull() as? X509Certificate
                clientObserved.set(peerCert?.let(KdeCerts::commonNameOf))

                ssl.outputStream.write((KdePacket.pingPacket("hello").toString() + "\n").toByteArray(StandardCharsets.UTF_8))
                ssl.outputStream.flush()
                assertTrue(latch.await(5, TimeUnit.SECONDS))
            }
            inboundThread.join(3000)

            assertEquals("peer_a_1234567890abcdef12345678", serverObserved.get())
            assertEquals("peer_b_1234567890abcdef12345678", clientObserved.get())
            assertEquals(KdePacket.TYPE_PING, serverMsg.get())
        } finally {
            server.close()
            dirA.deleteRecursively()
            dirB.deleteRecursively()
        }
    }

    @Test
    fun parseCommandListHandlesBothStringAndJsonObject() {
        val stringBody = JSONObject().put(
            "commandList",
            """{"cmd1":{"name":"Suspend","command":"systemctl suspend"}}""",
        )
        val objBody = JSONObject().put(
            "commandList",
            JSONObject().put("cmd2", JSONObject().put("name", "Lock").put("command", "loginctl lock-session")),
        )
        assertEquals("Suspend", KdePacket.parseCommandList(stringBody).single().name)
        assertEquals("Lock", KdePacket.parseCommandList(objBody).single().name)
    }

    @Test
    fun kdeConnectIsRegisteredInCatalogMiniAppsAndQuickActions() {
        assertNotNull(MiniApps.activities["kdeconnect"])
        assertEquals(Glyph.KdeConnect, MetroCatalog.apps.first { it.id == "kdeconnect" }.glyph)
        assertTrue(QuickAction.KdeConnect in QuickAction.entries)
        assertTrue(QuickAction.KdeConnect in QuickAction.toggles)
    }

    @Test
    fun mousepadPastePacketAndDesktopDetectionAreValid() {
        val pkt = KdePacket.mousepadPastePacket()
        assertEquals(KdePacket.TYPE_MOUSEPAD_REQUEST, pkt.optString("type"))
        val body = pkt.getJSONObject("body")
        assertEquals("v", body.optString("key"))
        assertTrue(body.optBoolean("ctrl", false))

        assertTrue(KdePacket.isDesktopDeviceType("desktop"))
        assertTrue(KdePacket.isDesktopDeviceType("Laptop"))
        assertFalse(KdePacket.isDesktopDeviceType("phone"))
        assertFalse(KdePacket.isDesktopDeviceType("tablet"))
        assertFalse(KdePacket.isDesktopDeviceType(""))
    }
}
