package net.ryuya_dev.arrowsbar

import org.json.JSONArray

internal data class LicenseEntry(
    val id: String,
    val title: String,
    val license: String,
    val asset: String,
    val version: String = "",
    val notice: String = "",
    val reference: Boolean = false,
) {
    /** 画面で開いた項目だけを展開する。共通本文は各項目で一度だけ参照する。 */
    fun load(read: (String) -> String): LicenseDetail {
        val raw = read(asset)
        val body = if (APACHE in raw) raw.replace(APACHE, read("legal/APACHE-2.0.txt")) else raw
        return LicenseDetail(body, if (notice.startsWith("legal/")) read(notice) else notice)
    }

    val isApp get() = id == "project"

    fun matches(query: String): Boolean =
        listOf(title, id, license, version).any { it.contains(query.trim(), ignoreCase = true) }
}

private const val APACHE = "{{APACHE-2.0.txt}}"

internal data class LicenseDetail(val body: String, val notice: String)

internal fun parseLicenses(app: String, notices: String, read: (String) -> String): List<LicenseEntry> {
    val array = JSONArray(read("legal/libraries.json"))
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
            item.getString("asset"),
            item.getString("version"),
            notice,
            item.optBoolean("reference"),
        )
    }
}
