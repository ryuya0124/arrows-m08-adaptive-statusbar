package net.ryuya_dev.arrowsbar

import org.json.JSONArray

internal data class LicenseEntry(
    val id: String,
    val title: String,
    val license: String,
    val body: String,
    val version: String = "",
    val notice: String = "",
    val reference: Boolean = false,
) {
    val isApp get() = id == "project"

    fun matches(query: String): Boolean =
        listOf(title, id, license, version).any { it.contains(query.trim(), ignoreCase = true) }
}

internal fun parseLicenses(app: String, notices: String, read: (String) -> String): List<LicenseEntry> {
    val array = JSONArray(read("legal/libraries.json"))
    val files = mutableMapOf<String, String>()
    fun asset(path: String) = files.getOrPut(path) { read(path) }
    return List(array.length()) { index ->
        val item = array.getJSONObject(index)
        val id = item.getString("id")
        val notice = item.optString("notice")
        val title = when (id) {
            "project" -> app
            "notices" -> notices
            else -> item.getString("title")
        }
        LicenseEntry(
            id, title, item.getString("license").replace("Apache License 2.0", "Apache-2.0"),
            asset(item.getString("asset")),
            if (id == "project") BuildConfig.VERSION_NAME else item.getString("version"),
            if (notice.startsWith("legal/")) asset(notice) else notice,
            item.optBoolean("reference"),
        )
    }
}
