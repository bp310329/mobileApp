package com.example.mobileapp.poi

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Locale
import kotlin.math.cos

/**
 * Lets a Gemini model choose the best POIs, judged by attractiveness, significance and how well
 * they are described, while keeping the picks roughly [PoiSelector.select]'s `minDistanceKm` apart.
 *
 * The candidates are sent as compact JSON lines with a short numeric id and their position as
 * kilometers east/north of the start, so the model can work out distances with plain arithmetic
 * (much more reliable for an LLM than great-circle math on lat/lon). The answer is requested as
 * JSON matching a response schema.
 *
 * @param apiKey Gemini API key (Google AI Studio). On the free plan, prompts may be used by Google
 *   to improve its products, and rate limits are low; busy/rate-limit responses are retried a few times.
 * @param model model name, e.g. `gemini-flash-latest` (an alias that follows the current Flash model).
 */
class GeminiPoiSelector(
    private val apiKey: String,
    private val model: String = DEFAULT_MODEL,
) : PoiSelector {

    override suspend fun select(
        candidates: List<Poi>,
        count: Int,
        minDistanceKm: Double,
        originLatitude: Double,
        originLongitude: Double,
    ): PoiSelection {
        require(count >= 1 && count < candidates.size) { "Need more than $count candidates, got ${candidates.size}" }
        if (apiKey.isBlank()) {
            throw PoiSelectionException("Gemini API key missing: set GEMINI_API_KEY in local.properties")
        }
        val prompt = buildPrompt(candidates, count, minDistanceKm, originLatitude, originLongitude)
        val request = buildRequest(prompt)

        val startedAt = System.currentTimeMillis()
        val picks = parsePicks(postWithRetries(request.toString()))
            .filter { it.number in 1..candidates.size }
            .distinctBy { it.number }
            .take(count)
        if (picks.isEmpty()) throw PoiSelectionException("Gemini didn't pick any of the candidates")
        val pois = picks.map { candidates[it.number - 1] }
        return PoiSelection(
            pois = pois,
            reasons = picks.zip(pois).associate { (pick, poi) -> poi.id to pick.reason },
            requestedCount = count,
            minDistanceKm = minDistanceKm,
            model = model,
            elapsedMs = System.currentTimeMillis() - startedAt,
        )
    }

    /** HTTP 429/500/503/504: rate-limited or overloaded; worth retrying. */
    private class ServerBusyException(message: String) : IOException(message)

    private suspend fun postWithRetries(body: String): String {
        var attempt = 0
        while (true) {
            try {
                return runInterruptible(Dispatchers.IO) { post(body) }
            } catch (e: ServerBusyException) {
                if (attempt >= RETRY_DELAYS_MS.size) throw PoiSelectionException(e.message!!, e)
                delay(RETRY_DELAYS_MS[attempt++])
            }
        }
    }

    private fun post(body: String): String {
        val connection = try {
            URL("$BASE_URL/$model:generateContent").openConnection() as HttpURLConnection
        } catch (e: IOException) {
            throw PoiSelectionException("Can't connect to Gemini API", e)
        }
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            connection.setRequestProperty("x-goog-api-key", apiKey)
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_OK) {
                return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
            val detail = connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                ?.let(::errorMessage)
            val message = "Gemini API error: HTTP $code" + (detail?.let { " – $it" } ?: "")
            throw when (code) {
                429, 500, 503, 504 -> ServerBusyException(message)
                else -> PoiSelectionException(message)
            }
        } catch (e: SocketTimeoutException) {
            // The model usually still finishes (and shows up in AI Studio); the answer is just lost.
            throw PoiSelectionException("Gemini didn't answer within ${READ_TIMEOUT_MS / 1000} s", e)
        } catch (e: IOException) {
            if (e is PoiSelectionException || e is ServerBusyException) throw e
            throw PoiSelectionException("Gemini API request failed: ${e.javaClass.simpleName} ${e.message.orEmpty()}", e)
        } finally {
            connection.disconnect()
        }
    }

    /** One pick from the model's answer; [number] is the candidate's 1-based id from the prompt. */
    data class Pick(val number: Int, val reason: String)

    companion object {
        const val DEFAULT_MODEL = "gemini-flash-latest"
        private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"
        private const val CONNECT_TIMEOUT_MS = 15_000
        /**
         * Time to wait for the whole answer: the server sends nothing until the model has finished
         * thinking, so this must cover the thinking time as well (see [THINKING_BUDGET]).
         */
        private const val READ_TIMEOUT_MS = 180_000
        /**
         * Upper limit on the model's thinking tokens. Without it, a thinking model may reason about
         * candidate distances for minutes. Gemini 3 models still accept `thinkingBudget`.
         */
        private const val THINKING_BUDGET = 2048
        private val RETRY_DELAYS_MS = longArrayOf(5_000, 15_000)
        private const val MAX_DESCRIPTION_LENGTH = 300

        /** Extra OSM tags that help judge a place; sent when present. */
        private val DETAIL_TAGS = listOf(
            "name:en", "historic", "tourism", "castle_type", "memorial", "artwork_type",
            "ruins", "religion", "ele", "heritage", "start_date", "inscription",
        )

        /** Gemini `responseSchema` (OpenAPI subset) for `{"selected": [{"id": 1, "reason": "…"}]}`. */
        private fun responseSchema() = JSONObject(
            """
            {
              "type": "OBJECT",
              "properties": {
                "selected": {
                  "type": "ARRAY",
                  "items": {
                    "type": "OBJECT",
                    "properties": {
                      "id": { "type": "INTEGER" },
                      "reason": { "type": "STRING" }
                    },
                    "required": ["id", "reason"]
                  }
                }
              },
              "required": ["selected"]
            }
            """.trimIndent()
        )

        fun buildRequest(prompt: String): JSONObject = JSONObject()
            .put("contents", JSONArray().put(
                JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", prompt)))
            ))
            .put("generationConfig", JSONObject()
                .put("responseMimeType", "application/json")
                .put("responseSchema", responseSchema())
                .put("thinkingConfig", JSONObject().put("thinkingBudget", THINKING_BUDGET)))

        fun buildPrompt(
            candidates: List<Poi>,
            count: Int,
            minDistanceKm: Double,
            originLatitude: Double,
            originLongitude: Double,
        ): String {
            val spacing = String.format(Locale.ROOT, "%.1f", minDistanceKm)
            val lines = candidates.mapIndexed { index, poi ->
                candidateJson(index + 1, poi, originLatitude, originLongitude).toString()
            }
            return """
                |You are planning a recreational round trip. Below are ${candidates.size} candidate points of interest (POIs) from OpenStreetMap, found around the trip's start point. Choose exactly $count of them: the best stops for the trip.
                |
                |Selection criteria, most important first:
                |1. Attractiveness: how worthwhile the place is to visit. A castle, museum, waterfall or notable viewpoint beats a wayside cross, a boundary stone or a small village.
                |2. Meaningfulness: historical, cultural or natural significance. "notable": true means the place has a Wikipedia or Wikidata entry. "class" is a rough pre-ranking from A (main attraction) to D (filler point). Use your own knowledge of the places too.
                |3. Description: prefer places that have a name and an informative description. Pick unnamed places without a description only when nothing better is left.
                |4. Terrain coverage: try not to choose attraction with large terrain coverage, such as national parks, reserves or forests. Smaller places like parks or bigger man-made structures are fine.
                |
                |Spacing: the chosen POIs should be at least about $spacing km apart from each other. "x" and "y" are the POI's position in km east and north of the start point, so the distance between two POIs is sqrt((x1 - x2)^2 + (y1 - y2)^2). When two good POIs are closer than $spacing km, choose only the better one, unless taking both is the only way to reach $count POIs.
                |
                |Answer with the "id" of each chosen POI, best first, each with a short reason (at most 15 words, in English).
                |
                |Candidates, one JSON object per line:
                |${lines.joinToString("\n")}
            """.trimMargin()
        }

        private fun candidateJson(number: Int, poi: Poi, originLatitude: Double, originLongitude: Double): JSONObject {
            val (x, y) = offsetKm(originLatitude, originLongitude, poi.latitude, poi.longitude)
            return JSONObject().apply {
                put("id", number)
                put("name", poi.name ?: JSONObject.NULL)
                put("category", poi.category)
                put("class", poi.poiClass.name)
                poi.description?.takeIf { it.isNotBlank() }?.let { put("description", it.truncate(MAX_DESCRIPTION_LENGTH)) }
                put("x", round2(x))
                put("y", round2(y))
                if ("wikipedia" in poi.tags || "wikidata" in poi.tags) put("notable", true)
                DETAIL_TAGS.forEach { key ->
                    val value = poi.tags[key]
                    if (!value.isNullOrBlank() && key != poi.category.substringBefore('=')) {
                        put(key, value.truncate(MAX_DESCRIPTION_LENGTH))
                    }
                }
            }
        }

        /** Equirectangular east/north offset in km; plenty accurate over a few dozen km. */
        private fun offsetKm(lat0: Double, lon0: Double, lat: Double, lon: Double): Pair<Double, Double> {
            val kmPerDegree = 111.32
            val x = (lon - lon0) * kmPerDegree * cos(Math.toRadians((lat + lat0) / 2))
            val y = (lat - lat0) * kmPerDegree
            return x to y
        }

        private fun round2(value: Double) = Math.round(value * 100) / 100.0

        private fun String.truncate(max: Int) = if (length <= max) this else take(max - 1).trimEnd() + "…"

        /** Reads the model's picks out of a `generateContent` response. */
        fun parsePicks(json: String): List<Pick> = try {
            val root = JSONObject(json)
            root.optJSONObject("promptFeedback")?.optString("blockReason")?.takeIf { it.isNotEmpty() }?.let {
                throw PoiSelectionException("Gemini refused the prompt: $it")
            }
            val candidate = root.optJSONArray("candidates")?.optJSONObject(0)
                ?: throw PoiSelectionException("Gemini returned no answer")
            val finishReason = candidate.optString("finishReason")
            val parts = candidate.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
            val text = (0 until parts.length())
                .map { parts.getJSONObject(it) }
                .filterNot { it.optBoolean("thought") }
                .joinToString("") { it.optString("text") }
            if (text.isBlank()) throw PoiSelectionException("Gemini returned an empty answer ($finishReason)")

            val selected = try {
                JSONObject(text).getJSONArray("selected")
            } catch (e: JSONException) {
                throw PoiSelectionException("Unreadable Gemini answer ($finishReason)", e)
            }
            (0 until selected.length()).mapNotNull { i ->
                val item = selected.optJSONObject(i) ?: return@mapNotNull null
                if (!item.has("id")) return@mapNotNull null
                Pick(item.optInt("id"), item.optString("reason").trim())
            }
        } catch (e: JSONException) {
            throw PoiSelectionException("Unreadable Gemini API response", e)
        }

        /** `error.message` of a Gemini error body, or `null` when it isn't one. */
        private fun errorMessage(body: String): String? = try {
            JSONObject(body).optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
        } catch (e: JSONException) {
            null
        }
    }
}
