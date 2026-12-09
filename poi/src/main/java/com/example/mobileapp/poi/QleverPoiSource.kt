package com.example.mobileapp.poi

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/**
 * Queries POIs (see [PoiCategories]) with SPARQL from the QLever OpenStreetMap endpoint
 * (osm2rdf data of the whole planet, usually up to ~2 weeks behind OSM).
 *
 * Much faster than the public Overpass API for the ring searches the app makes (about 0.3–1.5 s
 * instead of 50–100 s in tests), and not meant only for human-operated use.
 *
 * Elements are filtered by the distance of their centroid to the start point, so a big area (e.g.
 * a nature reserve) counts where its center is. When limited, a random sample of the matching
 * elements is returned (`ORDER BY RAND()`), so nodes, ways and relations are all represented.
 *
 * Only elements whose centroid lies within the [regionRelationId] area (Poland by default) are
 * returned; the check runs on the server, before the limit, so the limit counts only those.
 *
 * @param endpoint QLever SPARQL endpoint for the OSM planet dataset.
 * @param regionRelationId OSM relation whose area POIs must lie in; `null` = anywhere.
 */
class QleverPoiSource(
    private val endpoint: String = DEFAULT_ENDPOINT,
    private val regionRelationId: Long? = POLAND_RELATION_ID,
) : PoiSource {

    /**
     * Finds elements matching [rules] whose centroid lies in the ring between [innerRadiusMeters]
     * (exclusive) and [outerRadiusMeters] around the point; at most [limit] (all when `null`).
     *
     * @throws PoiQueryException on network, HTTP or parsing errors.
     */
    override suspend fun findPois(
        latitude: Double,
        longitude: Double,
        rules: List<PoiTagRule>,
        outerRadiusMeters: Int,
        innerRadiusMeters: Int,
        limit: Int?,
    ): PoiBatch {
        val query = buildQuery(latitude, longitude, rules, outerRadiusMeters, innerRadiusMeters, limit, regionRelationId)
        var attempt = 0
        while (true) {
            try {
                val json = runInterruptible(Dispatchers.IO) { post(query) }
                return parseResponse(json, limit)
            } catch (e: ServerBusyException) {
                if (attempt >= RETRY_DELAYS_MS.size) throw PoiQueryException(e.message!!, e)
                delay(RETRY_DELAYS_MS[attempt++])
            }
        }
    }

    /** HTTP 429/502/503/504: server overloaded or restarting; worth retrying. */
    private class ServerBusyException(message: String) : IOException(message)

    private fun post(query: String): String {
        val connection = try {
            URL(endpoint).openConnection() as HttpURLConnection
        } catch (e: IOException) {
            throw PoiQueryException("Can't connect to QLever", e)
        }
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Accept", "application/sparql-results+json")
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")

            val body = "query=" + URLEncoder.encode(query, "UTF-8")
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_OK) {
                return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
            // QLever reports query errors as JSON with an "exception" field.
            val detail = connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                ?.let(::errorMessage)
            val message = "QLever error: HTTP $code" + (detail?.let { " – ${it.take(200)}" } ?: "")
            throw when (code) {
                429, 502, 503, 504 -> ServerBusyException(message)
                else -> PoiQueryException(message)
            }
        } catch (e: SocketTimeoutException) {
            throw PoiQueryException("QLever didn't answer within ${READ_TIMEOUT_MS / 1000} s", e)
        } catch (e: IOException) {
            if (e is PoiQueryException || e is ServerBusyException) throw e
            throw PoiQueryException("QLever request failed: ${e.javaClass.simpleName} ${e.message.orEmpty()}", e)
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val DEFAULT_ENDPOINT = "https://qlever.dev/api/osm-planet"
        /** OSM relation of Poland's national border (admin_level 2). */
        const val POLAND_RELATION_ID = 49715L
        private const val USER_AGENT = "MobileApp-RoutePlanner/1.0 (Android)"
        private const val CONNECT_TIMEOUT_MS = 15_000
        /** Cold queries over large rings took up to ~15 s in tests; cached ones well under 1 s. */
        private const val READ_TIMEOUT_MS = 60_000
        private val RETRY_DELAYS_MS = longArrayOf(2_000, 5_000)

        private const val KEY_IRI = "https://www.openstreetmap.org/wiki/Key:"
        private const val ELEMENT_IRI = "https://www.openstreetmap.org/"

        /**
         * SPARQL for elements matching [rules], returning one row per tag of each element plus its
         * centroid (`?center`). The outer radius uses QLever's accelerated distance filter on the
         * element's geometry; the ring itself is then checked on the centroid. With
         * [regionRelationId], the centroid must also lie within that relation's area.
         */
        fun buildQuery(
            latitude: Double,
            longitude: Double,
            rules: List<PoiTagRule>,
            outerRadiusMeters: Int,
            innerRadiusMeters: Int = 0,
            limit: Int? = null,
            regionRelationId: Long? = null,
        ): String {
            require(rules.isNotEmpty()) { "No rules to query" }
            val point = String.format(Locale.ROOT, "\"POINT(%.6f %.6f)\"^^geo:wktLiteral", longitude, latitude)
            val (simple, conditional) = rules.partition { it.requiredTag == null }

            val patterns = simple.groupBy { it.key }.map { (key, keyRules) ->
                val values = keyRules.map { literal(it.value) }.distinct()
                if (values.size == 1) {
                    "{ ?osm ${keyIri(key)} ${values.single()} }"
                } else {
                    "{ ?osm ${keyIri(key)} ?v . VALUES ?v { ${values.joinToString(" ")} } }"
                }
            } + conditional.map { rule ->
                val (extraKey, extraValue) = rule.requiredTag!!
                "{ ?osm ${keyIri(rule.key)} ${literal(rule.value)} ; ${keyIri(extraKey)} ${literal(extraValue)} }"
            }

            val ringFilter = if (innerRadiusMeters > 0) {
                "?d > $innerRadiusMeters && ?d <= $outerRadiusMeters"
            } else {
                "?d <= $outerRadiusMeters"
            }
            return buildString {
                appendLine("PREFIX geo: <http://www.opengis.net/ont/geosparql#>")
                appendLine("PREFIX geof: <http://www.opengis.net/def/function/geosparql/>")
                appendLine("SELECT ?osm ?center ?key ?value WHERE {")
                appendLine("  {")
                appendLine("    SELECT DISTINCT ?osm ?center WHERE {")
                appendLine("      " + patterns.joinToString("\n      UNION "))
                appendLine("      ?osm geo:hasGeometry/geo:asWKT ?wkt .")
                // Only this form (one distance filter per geometry/point pair) is accelerated.
                appendLine("      FILTER (geof:metricDistance(?wkt, $point) <= $outerRadiusMeters)")
                appendLine("      BIND (geof:centroid(?wkt) AS ?center)")
                appendLine("      BIND (geof:metricDistance(?center, $point) AS ?d)")
                appendLine("      FILTER ($ringFilter)")
                if (regionRelationId != null) {
                    // Precomputed containment (ogc:sfContains) isn't in this dataset; checking the
                    // few centroids left after the distance filter against the polygon is cheap.
                    appendLine("      <${ELEMENT_IRI}relation/$regionRelationId> geo:hasGeometry/geo:asWKT ?region .")
                    appendLine("      FILTER (geof:sfWithin(?center, ?region))")
                }
                append("    }")
                if (limit != null) append(" ORDER BY RAND() LIMIT $limit")
                appendLine()
                appendLine("  }")
                appendLine("  ?osm ?key ?value .")
                appendLine("  FILTER (STRSTARTS(STR(?key), \"$KEY_IRI\"))")
                append("}")
            }
        }

        /** Groups the per-tag rows of a QLever JSON response into classified POIs. */
        fun parseResponse(json: String, limit: Int? = null): PoiBatch = try {
            val bindings = JSONObject(json).getJSONObject("results").getJSONArray("bindings")
            val tags = LinkedHashMap<String, MutableMap<String, String>>()
            val centers = HashMap<String, String>()
            for (i in 0 until bindings.length()) {
                val row = bindings.getJSONObject(i)
                val element = row.getJSONObject("osm").getString("value")
                val key = row.getJSONObject("key").getString("value").removePrefix(KEY_IRI)
                tags.getOrPut(element) { HashMap() }[key] = row.getJSONObject("value").getString("value")
                centers[element] = row.getJSONObject("center").getString("value")
            }
            val pois = tags.mapNotNull { (element, elementTags) ->
                toPoi(element, elementTags, centers.getValue(element))
            }
            PoiBatch(pois, limitReached = limit != null && tags.size >= limit)
        } catch (e: JSONException) {
            throw PoiQueryException("Unreadable QLever response", e)
        }

        private fun toPoi(elementIri: String, tags: Map<String, String>, centerWkt: String): Poi? {
            val (rule, poiClass) = PoiCategories.classify(tags) ?: return null
            val (lon, lat) = parsePoint(centerWkt) ?: return null
            return Poi(
                id = elementIri.removePrefix(ELEMENT_IRI), // "node/123", "way/456", "relation/789"
                name = tags["name"],
                category = rule.tag,
                description = tags["description"] ?: tags["description:en"],
                latitude = lat,
                longitude = lon,
                poiClass = poiClass,
                tags = tags,
            )
        }

        /** `POINT(lon lat)` → lon to lat, or `null` when it isn't a point. */
        internal fun parsePoint(wkt: String): Pair<Double, Double>? {
            val inner = wkt.trim().takeIf { it.startsWith("POINT(", ignoreCase = true) && it.endsWith(")") }
                ?.substring(6, wkt.trim().length - 1) ?: return null
            val parts = inner.trim().split(Regex("\\s+"))
            if (parts.size != 2) return null
            val lon = parts[0].toDoubleOrNull() ?: return null
            val lat = parts[1].toDoubleOrNull() ?: return null
            return lon to lat
        }

        private fun keyIri(key: String) = "<$KEY_IRI${key.replace(">", "%3E").replace(" ", "%20")}>"

        private fun literal(value: String) =
            "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

        private fun errorMessage(body: String): String? = try {
            JSONObject(body).optString("exception").takeIf { it.isNotBlank() }
        } catch (e: JSONException) {
            null
        }
    }
}
