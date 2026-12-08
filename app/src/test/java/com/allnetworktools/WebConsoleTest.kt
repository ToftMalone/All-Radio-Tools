package com.allnetworktools

import com.allnetworktools.data.web.WebConsoleServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class WebConsoleTest {
    private val got = LinkedBlockingQueue<String>()
    private val server = WebConsoleServer("secret12", { "<html>console</html>".toByteArray() }, { got += it })
    private val port = server.start(0, InetAddress.getLoopbackAddress())

    @After
    fun stop() = server.stop()

    private fun request(target: String, extra: String = ""): Pair<Socket, String> {
        val s = Socket(InetAddress.getLoopbackAddress(), port)
        s.soTimeout = 3_000
        s.getOutputStream().write("GET $target HTTP/1.1\r\nHost: phone\r\n$extra\r\n".toByteArray())
        val head = StringBuilder()
        val inp = s.getInputStream()
        while (!head.endsWith("\r\n\r\n")) { val c = inp.read(); if (c < 0) break; head.append(c.toChar()) }
        return s to head.toString()
    }

    @Test
    fun theAcceptKeyIsTheRfcsExample() {
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", WebConsoleServer.accept("dGhlIHNhbXBsZSBub25jZQ=="))
    }

    @Test
    fun withoutTheTokenNothingIsServed() {
        val (s, head) = request("/?t=wrong")
        assertTrue(head, head.startsWith("HTTP/1.1 403"))
        s.close()
        val (s2, head2) = request("/ws", "Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n")
        assertTrue(head2.startsWith("HTTP/1.1 403"))
        s2.close()
    }

    @Test
    fun thePageComesWithTheToken() {
        val (s, head) = request("/?t=secret12")
        assertTrue(head, head.startsWith("HTTP/1.1 200"))
        val body = s.getInputStream().readBytes().toString(Charsets.UTF_8)
        assertEquals("<html>console</html>", body)
    }

    @Test
    fun aWebSocketCarriesBothWays() {
        val (s, head) = request("/ws?t=secret12", "Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n")
        assertTrue(head, head.startsWith("HTTP/1.1 101"))
        assertTrue(head.contains("Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo="))
        // A masked text frame from the browser.
        val msg = "{\"cmd\":\"tune\",\"hz\":145500000}".toByteArray()
        val mask = byteArrayOf(0x12, 0x34, 0x56, 0x78)
        val out = s.getOutputStream()
        out.write(byteArrayOf(0x81.toByte(), (0x80 or msg.size).toByte()) + mask + ByteArray(msg.size) { (msg[it].toInt() xor mask[it and 3].toInt()).toByte() })
        out.flush()
        assertEquals(String(msg), got.poll(3, TimeUnit.SECONDS))
        // The server to the browser: a long text (16-bit length) and a binary frame.
        val deadline = System.currentTimeMillis() + 3_000
        while (server.clients == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        val long = "x".repeat(300)
        server.sendText(long)
        server.sendBinary(byteArrayOf(1, 2, 3))
        val inp = DataInputStream(s.getInputStream())
        assertEquals(0x81, inp.readUnsignedByte())
        assertEquals(126, inp.readUnsignedByte())
        assertEquals(300, inp.readUnsignedShort())
        assertEquals(long, String(ByteArray(300).also { inp.readFully(it) }))
        assertEquals(0x82, inp.readUnsignedByte())
        assertEquals(3, inp.readUnsignedByte())
        assertEquals(listOf<Byte>(1, 2, 3), ByteArray(3).also { inp.readFully(it) }.toList())
        s.close()
    }

    @Test
    fun tokensAreLongAndDifferent() {
        val a = WebConsoleServer.newToken()
        assertEquals(12, a.length)
        assertTrue(a != WebConsoleServer.newToken())
    }
}
