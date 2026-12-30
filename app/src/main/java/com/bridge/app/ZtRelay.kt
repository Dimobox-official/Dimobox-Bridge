package com.bridge.app

import java.io.IOException
import java.net.Socket
import kotlin.concurrent.thread

/**
 * One worker per direction, including the calling thread. Native operations return
 * byte counts, zero for EOF and negative errno on failure. A timeout only wakes
 * the operation to check for cancellation, it does not end an idle connection.
 */
internal inline fun relayZeroTier(
    client: Socket,
    wouldBlock: Int,
    crossinline send: (ByteArray, Int) -> Int,
    crossinline finishSending: () -> Unit,
    receive: (ByteArray) -> Int,
) {
    val upload = thread(isDaemon = true, name = "zt-upload") {
        try {
            val input = client.getInputStream()
            val buffer = ByteArray(32 * 1024)
            while (!client.isClosed) {
                var pending = input.read(buffer)
                if (pending < 0) {
                    if (!client.isClosed) finishSending()
                    break
                }
                while (pending > 0 && !client.isClosed) {
                    val written = send(buffer, pending)
                    if (written == wouldBlock) continue
                    if (written !in 1..pending) throw IOException("ZeroTier write: $written")
                    pending -= written
                    // This libzt JNI binding only supports offset zero reliably.
                    if (pending > 0) System.arraycopy(buffer, written, buffer, 0, pending)
                }
            }
        } catch (_: IOException) {
            runCatching { client.close() }
        }
    }

    try {
        val output = client.getOutputStream()
        val buffer = ByteArray(32 * 1024)
        while (!client.isClosed) {
            val size = receive(buffer)
            if (size == wouldBlock) continue
            if (size == 0) {
                client.shutdownOutput()
                break
            }
            if (size !in 1..buffer.size) throw IOException("ZeroTier read: $size")
            output.write(buffer, 0, size)
        }
    } catch (_: IOException) {
        runCatching { client.close() }
    } finally {
        // libzt is built without LWIP_NETCONN_FULLDUPLEX. The owner must wait
        // for both workers before closing or reusing the native descriptor.
        upload.join()
    }
}
