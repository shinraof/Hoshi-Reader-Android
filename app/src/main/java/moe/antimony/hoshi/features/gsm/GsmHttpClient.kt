package moe.antimony.hoshi.features.gsm

import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

internal data class GsmImportResponse(
    val importedCount: Int,
    val warningCount: Int,
    val warnings: List<String>,
)

internal class GsmHttpException(
    val statusCode: Int,
    override val message: String,
) : IOException(message)

internal interface GsmHttpClient {
    suspend fun ping(baseUrl: String)
    suspend fun importExstatic(
        baseUrl: String,
        filename: String,
        csvBytes: ByteArray,
        fallbackCount: Int,
    ): GsmImportResponse
}

@Singleton
internal class OkHttpGsmHttpClient @Inject constructor() : GsmHttpClient {
    private val json = Json { ignoreUnknownKeys = true }

    private val pingClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    private val importClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    override suspend fun ping(baseUrl: String) {
        val normalized = GsmUrlValidator.requireValidBaseUrl(baseUrl)
        val request = Request.Builder()
            .url("$normalized/get_status")
            .get()
            .build()
        awaitCall(pingClient.newCall(request)) { response ->
            response.body?.close()
            if (!response.isSuccessful) {
                throw GsmHttpException(response.code, "HTTP ${response.code}")
            }
        }
    }

    override suspend fun importExstatic(
        baseUrl: String,
        filename: String,
        csvBytes: ByteArray,
        fallbackCount: Int,
    ): GsmImportResponse {
        val normalized = GsmUrlValidator.requireValidBaseUrl(baseUrl)
        val safeFilename = filename.map { ch ->
            when (ch) {
                '"', '\r', '\n', '/', '\\' -> '_'
                else -> ch
            }
        }.joinToString("")
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                safeFilename,
                csvBytes.toRequestBody("text/csv; charset=utf-8".toMediaType()),
            )
            .build()
        val request = Request.Builder()
            .url("$normalized/api/import-exstatic")
            .post(multipart)
            .build()

        return awaitCall(importClient.newCall(request)) { response ->
            val code = response.code
            val bodyText = response.body?.string().orEmpty()
            val parsed = runCatching { json.parseToJsonElement(bodyText) as? JsonObject }.getOrNull()
            if (!response.isSuccessful) {
                val detail = (parsed?.get("error") as? JsonPrimitive)
                    ?.contentOrNull
                    ?.takeIf { it.isNotBlank() }
                    ?: if (bodyText.isBlank()) {
                        "HTTP $code"
                    } else {
                        "HTTP $code: $bodyText"
                    }
                throw GsmHttpException(code, detail)
            }

            val importedCount = (parsed?.get("imported_count") as? JsonPrimitive)?.intOrNull ?: fallbackCount
            val warningCount = (parsed?.get("warning_count") as? JsonPrimitive)?.intOrNull ?: 0
            val warnings = (parsed?.get("warnings") as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?.take(10)
                ?: emptyList()
            GsmImportResponse(
                importedCount = importedCount,
                warningCount = warningCount,
                warnings = warnings,
            )
        }
    }

    private suspend fun <T> awaitCall(call: Call, transform: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val value = response.use { transform(it) }
                        if (continuation.isActive) {
                            continuation.resume(value)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(error)
                        }
                    }
                }
            })
        }
}
