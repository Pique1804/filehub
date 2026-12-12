package com.filehub.backup

import org.json.JSONObject
import java.time.LocalDate

/** Saved rules are private and re-evaluated by the server, never materialized as album members. */
internal data class SmartRule(
    val id: Long = 0,
    val name: String = "",
    val query: String = "",
    val from: String = "",
    val to: String = "",
    val kind: String = "all",
    val lat: Double? = null,
    val lon: Double? = null,
    val radius: String = "5",
) {
    private val radiusKm get() = radius.trim().replace(',', '.').toDoubleOrNull()
    val hasFilter get() = query.isNotBlank() || from.isNotEmpty() || to.isNotEmpty() || kind != "all" || lat != null
    val validRange get() = runCatching {
        val start = from.takeIf { it.isNotEmpty() }?.let { LocalDate.parse(it) }
        val end = to.takeIf { it.isNotEmpty() }?.let { LocalDate.parse(it) }
        start == null || end == null || !start.isAfter(end)
    }.getOrDefault(false)
    val validLocation get() = (lat == null && lon == null) ||
        (lat != null && lat in -90.0..90.0 && lon != null && lon in -180.0..180.0 && radiusKm?.let { it in 0.1..20000.0 } == true)
    val canPreview get() = hasFilter && validRange && validLocation && kind in listOf("all", "photo", "video")
    val canSave get() = canPreview && name.isNotBlank()

    fun json() = JSONObject().apply {
        if (id > 0) put("id", id)
        put("name", name.trim())
        put("query", query.trim())
        put("kind", kind)
        put("from", from)
        put("to", to)
        if (lat != null && lon != null) {
            put("lat", lat)
            put("lon", lon)
            put("radiusKm", radiusKm)
        }
    }

    companion object {
        fun parse(source: JSONObject) = SmartRule(
            source.getLong("id"), source.getString("name"), source.optString("query"),
            source.optString("from"), source.optString("to"), source.optString("kind", "all"),
            source.optDouble("lat", Double.NaN).takeIf { it.isFinite() },
            source.optDouble("lon", Double.NaN).takeIf { it.isFinite() },
            source.optString("radiusKm", "5"),
        )
    }
}

internal data class SmartAlbum(val rule: SmartRule, val count: Int, val coverSource: String, val coverPath: String)
internal data class SmartMatches(val total: Int, val photos: List<Photo>, val more: Boolean)

internal object SmartAlbums {
    suspend fun list(): List<SmartAlbum> {
        val array = profileRequest("/api/smart-albums").getJSONArray("albums")
        return List(array.length()) { index ->
            val o = array.getJSONObject(index)
            SmartAlbum(SmartRule.parse(o), o.getInt("count"), o.optString("coverSource"), o.optString("coverPath"))
        }
    }

    private fun matches(o: JSONObject): SmartMatches {
        val photos = o.getJSONArray("photos")
        return SmartMatches(o.getInt("count"), List(photos.length()) { Api.parsePhoto(photos.getJSONObject(it)) }, o.optBoolean("hasMore"))
    }

    suspend fun preview(rule: SmartRule): SmartMatches {
        require(rule.canPreview)
        return matches(profileRequest("/api/smart-albums/preview", rule.json()))
    }

    suspend fun photos(id: Long, offset: Int) =
        matches(profileRequest("/api/smart-albums/photos?id=$id&offset=$offset&limit=240"))

    suspend fun save(rule: SmartRule): Long {
        require(rule.canSave)
        return profileRequest("/api/smart-albums/save", rule.json()).getLong("id")
    }

    suspend fun delete(id: Long) {
        check(profileRequest("/api/smart-albums/delete", JSONObject().put("id", id)).getBoolean("ok"))
    }
}
