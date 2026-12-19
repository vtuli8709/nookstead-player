package com.vtuli8709.nookstead.core.update

import org.json.JSONObject

/** What `<base>/android.json` advertises: `{version, apk, notes?}`. */
data class UpdateManifest(
    val version: String = "",
    val apk: String = "",
    val notes: String = ""
) {
    val isComplete: Boolean get() = version.isNotEmpty() && apk.isNotEmpty()

    companion object {
        fun parse(text: String): UpdateManifest {
            val json = JSONObject(text)
            fun text(key: String): String =
                if (!json.has(key) || json.isNull(key)) "" else json.optString(key, "")
            return UpdateManifest(
                version = text("version").trim(),
                apk = text("apk").trim(),
                notes = text("notes")
            )
        }
    }
}
