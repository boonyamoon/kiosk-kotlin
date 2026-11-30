package com.pos.kiosk.feature.payment

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** Turns the gateway's base64 image into a bitmap; null when it isn't one. */
fun interface QrDecoder {
    suspend fun decode(base64: String): ImageBitmap?
}

class AndroidQrDecoder @Inject constructor() : QrDecoder {
    override suspend fun decode(base64: String): ImageBitmap? = withContext(Dispatchers.Default) {
        try {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class QrDecoderModule {
    @Binds abstract fun qrDecoder(impl: AndroidQrDecoder): QrDecoder
}
