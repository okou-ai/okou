package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.SignedTransferHttpException
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Storage rejections retain their retry metadata and never imply lost workspace access. */
suspend fun <T> SignedTransferClient.downloadChatArchive(url: String, read: (InputStream) -> T): T =
    withContext(Dispatchers.IO) {
        val address = url.toHttpUrlOrNull() ?: throw ApiFailure.IncompatibleResponse()
        try {
            download(address, read)
        } catch (error: IOException) {
            if (error is SignedTransferHttpException) throw error
            throw ApiFailure.Network(error)
        } catch (_: SerializationException) {
            throw ApiFailure.IncompatibleResponse()
        } catch (_: IllegalArgumentException) {
            throw ApiFailure.IncompatibleResponse()
        }
    }
