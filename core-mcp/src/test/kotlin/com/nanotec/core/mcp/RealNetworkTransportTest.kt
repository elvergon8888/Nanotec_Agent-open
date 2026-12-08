package com.nanotec.core.mcp

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.CertificatePinner
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class RealNetworkTransportTest {
    private val token = "test-oauth-token"

    private data class TlsFixture(
        val serverCertificates: HandshakeCertificates,
        val clientCertificates: HandshakeCertificates,
        val pin: String
    )

    private fun tlsFixture(): TlsFixture {
        val certificate = HeldCertificate.Builder()
            .commonName("localhost")
            .addSubjectAlternativeName("localhost")
            .build()
        val server = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val client = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        return TlsFixture(server, client, CertificatePinner.pin(certificate.certificate).removePrefix("sha256/"))
    }

    private fun httpsClient(certificates: HandshakeCertificates): OkHttpClient =
        OkHttpClient.Builder()
            .sslSocketFactory(certificates.sslSocketFactory(), certificates.trustManager)
            .build()

    @Test
    fun `real SSE transport uses bearer token and trusted pinned TLS certificate`() = runBlocking {
        val tls = tlsFixture()
        val server = MockWebServer()
        server.useHttps(tls.serverCertificates.sslSocketFactory(), false)
        val sseBody = buildString {
            append("event: endpoint\ndata: /rpc\n\n")
            append("data: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}\n\n")
            append("data: {\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"tools\":[{\"name\":\"ping\"}]}}\n\n")
        }
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseBody)
                .throttleBody(1, 5, TimeUnit.MILLISECONDS)
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(""))
        server.enqueue(MockResponse().setResponseCode(200).setBody(""))
        server.start()
        try {
            val config = McpServerConfig(
                name = "sse",
                transport = McpTransportType.HTTP_SSE,
                target = "https://localhost:${server.port}/sse",
                headers = mapOf("Authorization" to "Bearer $token"),
                pinnedCertSha256 = tls.pin
            )
            val transport = HttpSseMcpTransport(
                baseHttp = httpsClient(tls.clientCertificates),
                rpcTimeoutMs = 5_000L,
                dnsOverride = Dns.SYSTEM
            )
            transport.connect(config)
            val result = transport.sendRpc("tools/list")

            assertEquals(McpConnectionState.READY, transport.state.value)
            assertEquals("ping", result["tools"]?.jsonArray?.get(0)?.jsonObject?.get("name")?.jsonPrimitive?.content)
            assertEquals(0, transport.pendingRpcCount())
            val handshake = server.takeRequest()
            assertEquals("Bearer $token", handshake.getHeader("Authorization"))
            repeat(2) {
                assertEquals("Bearer $token", server.takeRequest().getHeader("Authorization"))
            }
            transport.disconnect()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `real WebSocket transport uses bearer token and trusted pinned TLS certificate`() = runBlocking {
        val tls = tlsFixture()
        val server = MockWebServer()
        server.useHttps(tls.serverCertificates.sslSocketFactory(), false)
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val request = Json.parseToJsonElement(text).jsonObject
                val id = request["id"]!!.jsonPrimitive.long
                val method = request["method"]!!.jsonPrimitive.content
                val result = if (method == "tools/list") {
                    buildJsonObject {
                        putJsonArray("tools") {
                            add(buildJsonObject { put("name", "ping") })
                        }
                    }
                } else {
                    buildJsonObject {}
                }
                webSocket.send(buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("result", result)
                }.toString())
            }
        }))
        server.start()
        try {
            val config = McpServerConfig(
                name = "ws",
                transport = McpTransportType.WEBSOCKET,
                target = "wss://localhost:${server.port}/ws",
                headers = mapOf("Authorization" to "Bearer $token"),
                pinnedCertSha256 = tls.pin
            )
            val transport = WebSocketMcpTransport(
                baseHttp = httpsClient(tls.clientCertificates),
                rpcTimeoutMs = 2_000L,
                dnsOverride = Dns.SYSTEM
            )
            transport.connect(config)
            val result = transport.sendRpc("tools/list")

            assertEquals(McpConnectionState.READY, transport.state.value)
            assertEquals("ping", result["tools"]?.jsonArray?.get(0)?.jsonObject?.get("name")?.jsonPrimitive?.content)
            assertEquals(0, transport.pendingRpcCount())
            assertEquals("Bearer $token", server.takeRequest().getHeader("Authorization"))
            transport.disconnect()
        } finally {
            server.shutdown()
        }
    }
}
