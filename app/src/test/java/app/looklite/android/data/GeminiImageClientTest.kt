package app.looklite.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiImageClientTest {

    @Test
    fun buildRequestJson_containsPromptAndImageInlineData() {
        val json = GeminiImageClient.buildRequestJson("QUJD", "Make it G7X flash")
        assertTrue(json.contains("\"Make it G7X flash\""))
        assertTrue(json.contains("\"QUJD\""))
        assertTrue(json.contains("\"image/jpeg\""))
        assertTrue(json.contains("\"IMAGE\""))
        assertTrue(json.contains("\"TEXT\""))
    }

    @Test
    fun extractBase64Image_parsesValidResponse() {
        val sample = """
            {
              "candidates": [
                {
                  "content": {
                    "parts": [
                      { "text": "Here is your edited image." },
                      {
                        "inlineData": {
                          "mimeType": "image/png",
                          "data": "iVBORw0KGgo="
                        }
                      }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()

        val result = GeminiImageClient.extractBase64Image(sample)
        assertTrue(result.isSuccess)
        assertEquals("iVBORw0KGgo=", result.getOrNull())
    }

    @Test
    fun extractBase64Image_returnsFailureOnApiError() {
        val errorJson = """
            {
              "error": {
                "code": 400,
                "message": "API key not valid. Please pass a valid API key."
              }
            }
        """.trimIndent()

        val result = GeminiImageClient.extractBase64Image(errorJson)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("API key not valid") == true)
    }

    @Test
    fun extractBase64Image_returnsFailureWhenNoImageReturned() {
        val textOnly = """
            {
              "candidates": [
                {
                  "content": {
                    "parts": [
                      { "text": "Cannot process this request." }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()

        val result = GeminiImageClient.extractBase64Image(textOnly)
        assertTrue(result.isFailure)
    }
}
