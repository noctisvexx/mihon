package tachiyomi.source.js

import kotlinx.serialization.Serializable

/** A comic source listed in a Venera-style repository index. */
@Serializable
data class JsRepoSource(
    val name: String,
    val key: String,
    val version: String = "",
    val fileName: String? = null,
    val filename: String? = null,
    val url: String? = null,
    val description: String? = null,
) {
    val scriptFileName: String?
        get() = fileName ?: filename
}

/** An installed JavaScript comic source. */
@Serializable
data class InstalledJsSource(
    val key: String,
    val name: String,
    val version: String = "",
    val repoUrl: String,
    val scriptUrl: String,
    val description: String? = null,
    val language: String = "zh",
    val enabled: Boolean = true,
)
