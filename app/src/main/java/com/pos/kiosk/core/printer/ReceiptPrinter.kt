package com.pos.kiosk.core.printer

import com.pos.kiosk.core.common.AppError
import com.pos.kiosk.core.common.AppResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

data class PrinterTarget(val host: String, val port: Int)

/** A printer reached over the network. The device's own printer is [com.pos.kiosk.core.printer.builtin.BuiltInPrinter]. */
interface ReceiptPrinter {
    suspend fun print(target: PrinterTarget, image: MonochromeImage, copies: Int = 1): AppResult<Unit>
}

/**
 * Raw ESC/POS over TCP (port 9100), the protocol LAN thermal printers speak.
 * Jobs are serialized: most LAN printers accept a single connection, so a second concurrent socket
 * (receipt + admin test page, or a double "print again") would fail or interleave.
 */
@Singleton
class EscPosLanPrinter @Inject constructor() : ReceiptPrinter {

    private val printerLock = Mutex()

    // A socket write has no timeout of its own (SO_TIMEOUT covers reads only), so a printer that stops taking data
    // would hold the lock, and every later receipt, indefinitely. Closing the socket from here ends such a write. Its
    // own thread: it must fire whatever happens to the caller.
    private val watchdog = ScheduledThreadPoolExecutor(1) { task -> Thread(task, "lan-printer-watchdog").apply { isDaemon = true } }
        .apply { removeOnCancelPolicy = true }

    override suspend fun print(target: PrinterTarget, image: MonochromeImage, copies: Int): AppResult<Unit> {
        val payload = withContext(Dispatchers.Default) { EscPosRaster.encode(image) }
        return printerLock.withLock {
            // Deliberately NOT cancellable once the socket work starts: a customer tapping "done" (which
            // clears the success screen's scope) must not cut a receipt off halfway. The connect timeout
            // and the write watchdog bound how long this can block.
            withContext(Dispatchers.IO) {
                try {
                    Socket().use { socket ->
                        socket.connect(InetSocketAddress(target.host, target.port), CONNECT_TIMEOUT_MS)
                        val output = socket.getOutputStream()
                        repeat(copies.coerceIn(1, 3)) { writeOrClose(socket, output, payload) }
                        output.flush()
                    }
                    AppResult.Success(Unit)
                } catch (e: IOException) {
                    AppResult.Failure(AppError.PrinterUnavailable)
                }
            }
        }
    }

    /** Writes in chunks, each with [STALL_TIMEOUT_MS] to be taken, so a long receipt isn't limited as a whole. */
    private fun writeOrClose(socket: Socket, output: OutputStream, payload: ByteArray) {
        var offset = 0
        while (offset < payload.size) {
            val length = minOf(CHUNK_BYTES, payload.size - offset)
            val stall = watchdog.schedule({ runCatching { socket.close() } }, STALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            try {
                output.write(payload, offset, length)
            } finally {
                stall.cancel(false)
            }
            offset += length
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 5_000
        const val STALL_TIMEOUT_MS = 10_000L
        const val CHUNK_BYTES = 4_096
    }
}
