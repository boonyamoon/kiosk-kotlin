package com.pos.kiosk.core.printer

import com.pos.kiosk.core.common.AppError
import com.pos.kiosk.core.common.AppResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class EscPosLanPrinterTest {
    @Test(timeout = 30_000)
    fun `a printer that stops taking data fails the job instead of hanging it`() = runBlocking {
        ServerSocket().use { server ->
            server.receiveBufferSize = 1_024
            server.bind(InetSocketAddress("127.0.0.1", 0))
            // Connected (the kernel completes the handshake) but never read, and far more than the buffers hold.
            val image = MonochromeImage(576, 120_000, ByteArray(72 * 120_000))

            val result = EscPosLanPrinter().print(PrinterTarget("127.0.0.1", server.localPort), image)

            assertEquals(AppResult.Failure(AppError.PrinterUnavailable), result)
        }
    }

    @Test(timeout = 30_000)
    fun `every copy reaches the printer whole`() = runBlocking {
        ServerSocket(0).use { server ->
            var received = ByteArray(0)
            val reader = thread { server.accept().use { received = it.getInputStream().readBytes() } }
            val image = MonochromeImage(576, 700, ByteArray(72 * 700) { it.toByte() })

            val result = EscPosLanPrinter().print(PrinterTarget("127.0.0.1", server.localPort), image, copies = 2)
            reader.join()

            assertEquals(AppResult.Success(Unit), result)
            val one = EscPosRaster.encode(image)
            assertArrayEquals(one + one, received)
        }
    }
}
