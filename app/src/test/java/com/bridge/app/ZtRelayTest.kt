package com.bridge.app

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ZtRelayTest {
    private fun loopback(block: (Socket, Socket) -> Unit) {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
            Socket(listener.inetAddress, listener.localPort).use { client ->
                client.soTimeout = 3_000
                listener.accept().use { bridge -> block(client, bridge) }
            }
        }
    }

    @Test(timeout = 8_000)
    fun partialWritesAndTimeoutsPreserveRequestAndReplyAfterFin() = loopback { client, bridge ->
        val request = ByteArray(150_007) { (it * 31).toByte() }
        val reply = "response after EOF".toByteArray()
        val result = FutureTask {
            client.getOutputStream().write(request)
            client.shutdownOutput()
            client.getInputStream().readBytes()
        }
        thread(isDaemon = true) { result.run() }
        val sent = ByteArrayOutputStream()
        val fin = CountDownLatch(1)
        var sends = 0
        var reads = 0
        relayZeroTier(bridge, -11, send = { data, length ->
            if (sends++ % 5 == 0) -11 else minOf(997, length).also { sent.write(data, 0, it) }
        }, finishSending = { fin.countDown() }, receive = { data ->
            when (reads++) {
                0 -> -11
                1 -> {
                    assertTrue(fin.await(3, TimeUnit.SECONDS))
                    reply.copyInto(data)
                    reply.size
                }
                else -> 0
            }
        })
        assertArrayEquals(request, sent.toByteArray())
        assertArrayEquals(reply, result.get(3, TimeUnit.SECONDS))
    }

    @Test(timeout = 8_000)
    fun remoteFinKeepsLocalUploadOpen() = loopback { client, bridge ->
        val result = FutureTask {
            val eof = client.getInputStream().read()
            client.getOutputStream().write(42)
            client.shutdownOutput()
            eof
        }
        thread(isDaemon = true) { result.run() }
        val sent = ByteArrayOutputStream()
        relayZeroTier(bridge, -11, send = { data, length ->
            sent.write(data, 0, length)
            length
        }, finishSending = {}, receive = { 0 })
        assertEquals(-1, result.get(3, TimeUnit.SECONDS))
        assertArrayEquals(byteArrayOf(42), sent.toByteArray())
    }

    @Test(timeout = 5_000)
    fun readErrorUnblocksLocalUpload() = loopback { _, bridge ->
        relayZeroTier(bridge, -11, send = { _, length -> length }, finishSending = {}, receive = { -104 })
        assertTrue(bridge.isClosed)
    }

    @Test(timeout = 5_000)
    fun zeroByteWriteAbortsInsteadOfLosingDataOrSpinning() = loopback { client, bridge ->
        client.getOutputStream().write(42)
        relayZeroTier(bridge, -11, send = { _, _ -> 0 }, finishSending = {}, receive = {
            Thread.sleep(5)
            -11
        })
        assertTrue(bridge.isClosed)
    }
}
