package app.looklite.android.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object GeminiImageClient {

    private val MODEL_CANDIDATES = listOf(
        "gemini-2.5-flash-image",
        "gemini-2.5-flash-image-preview"
    )
    private const val MAX_INPUT_EDGE = 1536

    suspend fun editImage(
        apiKey: String,
        sourceBitmap: Bitmap,
        prompt: String
    ): Result<Bitmap> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("Gemini API key is missing."))
        }
        val cleanPrompt = prompt.trim()
        if (cleanPrompt.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Prompt cannot be empty."))
        }

        val scale = min(1f, MAX_INPUT_EDGE.toFloat() / max(sourceBitmap.width, sourceBitmap.height).toFloat())
        val targetW = max(1, (sourceBitmap.width * scale).roundToInt())
        val targetH = max(1, (sourceBitmap.height * scale).roundToInt())
        val scaled = if (scale < 0.999f) {
            Bitmap.createScaledBitmap(sourceBitmap, targetW, targetH, true)
        } else {
            sourceBitmap
        }

        val base64Jpeg = try {
            val baos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 90, baos)
            Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        } finally {
            if (scaled !== sourceBitmap && !scaled.isRecycled) {
                scaled.recycle()
            }
        }

        val payload = buildRequestJson(base64Jpeg, cleanPrompt)
        var lastError: Throwable = IllegalStateException("Failed to reach Gemini API")

        for (modelId in MODEL_CANDIDATES) {
            val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$modelId:generateContent?key=$cleanKey"
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 20_000
                    readTimeout = 60_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }

                conn.outputStream.use { os ->
                    os.write(payload.toByteArray(Charsets.UTF_8))
                }

                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""

                if (code !in 200..299) {
                    val parsedErr = extractBase64Image(body).exceptionOrNull()?.message
                    lastError = if (code == 429 || parsedErr?.contains("quota", ignoreCase = true) == true) {
                        IllegalStateException(
                            "Gemini Image API requires billing (free tier quota is 0). Use \"Copy & Open Gemini\" for free editing."
                        )
                    } else {
                        IllegalStateException(parsedErr ?: "HTTP $code from Gemini API")
                    }
                    if (code == 404) continue
                    return@withContext Result.failure(lastError)
                }

                val base64Out = extractBase64Image(body).getOrElse {
                    return@withContext Result.failure(it)
                }
                val bytes = Base64.decode(base64Out, Base64.DEFAULT)
                val outBmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    ?: return@withContext Result.failure(IllegalStateException("Failed to decode AI image."))
                return@withContext Result.success(outBmp)
            } catch (t: Throwable) {
                return@withContext Result.failure(t)
            } finally {
                conn?.disconnect()
            }
        }
        Result.failure(lastError)
    }

    internal fun buildRequestJson(base64Jpeg: String, prompt: String): String {
        val inlineData = JSONObject().apply {
            put("mimeType", "image/jpeg")
            put("data", base64Jpeg)
        }
        val parts = JSONArray().apply {
            put(JSONObject().put("text", prompt))
            put(JSONObject().put("inlineData", inlineData))
        }
        val contents = JSONArray().apply {
            put(JSONObject().put("parts", parts))
        }
        val generationConfig = JSONObject().apply {
            put("responseModalities", JSONArray().apply {
                put("IMAGE")
                put("TEXT")
            })
        }
        return JSONObject().apply {
            put("contents", contents)
            put("generationConfig", generationConfig)
        }.toString()
    }

    internal fun extractBase64Image(responseJson: String): Result<String> {
        return try {
            val root = JSONObject(responseJson)
            val err = root.optJSONObject("error")
            if (err != null) {
                val msg = err.optString("message", "Gemini API error")
                return Result.failure(IllegalStateException(msg))
            }
            val candidates = root.optJSONArray("candidates")
                ?: return Result.failure(IllegalStateException("No candidates returned by Gemini."))
            for (i in 0 until candidates.length()) {
                val cand = candidates.getJSONObject(i)
                val parts = cand.optJSONObject("content")?.optJSONArray("parts") ?: continue
                for (j in 0 until parts.length()) {
                    val part = parts.getJSONObject(j)
                    val inlineData = part.optJSONObject("inlineData")
                        ?: part.optJSONObject("inline_data")
                        ?: continue
                    val data = inlineData.optString("data", "")
                    if (data.isNotEmpty()) {
                        return Result.success(data)
                    }
                }
            }
            Result.failure(IllegalStateException("Gemini did not return an image."))
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }
}
