package com.anod.appwatcher.github

import android.net.Uri
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// A slash cannot occur in an Android package name. Keep both watchlist keys stable across backups.
internal const val GITHUB_PREFIX = "github:"

internal class GitHubRepository private constructor(val name: String) {
    val id = GITHUB_PREFIX + name.lowercase()
    val releasesUrl = "https://github.com/$name/releases"
    val feedUrl = "https://github.com/${name.lowercase()}/releases.atom"

    fun releaseUrl(tag: String): String = if (tag.isEmpty()) releasesUrl else "$releasesUrl/tag/${Uri.encode(tag)}"

    companion object {
        fun fromId(id: String): GitHubRepository? = if (id.startsWith(GITHUB_PREFIX)) parse(id.removePrefix(GITHUB_PREFIX)) else null

        private val repository = Regex(
            """(?:https://github\.com/)?([a-zA-Z0-9-]{1,39})/([a-zA-Z0-9_.-]{1,100})(?:/releases(?:\.atom|/latest|/tag/[^?#]+)?)?/?""",
            RegexOption.IGNORE_CASE
        )

        fun parse(input: String): GitHubRepository? {
            val text = input.trim()
            val url = text.startsWith("https://github.com/", ignoreCase = true)
            val path = if (url) text.substringBefore('?').substringBefore('#').removeSuffix(".git") else text
            val match = repository.matchEntire(path) ?: return null
            val (owner, repo) = match.destructured
            if (repo == "." || repo == "..") return null
            return GitHubRepository("$owner/$repo")
        }
    }
}

internal data class RepositoryImport(val repositories: List<GitHubRepository>, val skipped: Int, val title: String? = null)

// Recognize even malformed exports and links before they can reach Play search.
internal fun isRepositoryInput(text: String): Boolean =
    text.startsWith("{") || text.startsWith("[") || text.lineSequence().any {
        val line = it.trim()
        line.startsWith("obtainium:", ignoreCase = true) ||
            line.startsWith("https://apps.obtainium.imranr.dev/", ignoreCase = true) ||
            line.startsWith("https://github.com/", ignoreCase = true) ||
            GitHubRepository.parse(line) != null
    }

private const val OBTAINIUM_REDIRECT = "https://apps.obtainium.imranr.dev/redirect?r="

internal fun parseRepositories(input: String): RepositoryImport {
    val text = input.trim()
    var title: String? = null
    val candidates = if (text.startsWith("{") || text.startsWith("[")) {
        val root = parseJson(text)
        title = (root as? JsonObject)?.let { obj ->
            listOf("title", "name").firstNotNullOfOrNull { key ->
                (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
            }
        }
        obtainiumRepositories(root)
    } else {
        text.lines().filterNot { it.isBlank() }.flatMap { line ->
            val trimmed = line.trim()
            val link = when {
                trimmed.startsWith("${OBTAINIUM_REDIRECT}obtainium://") -> trimmed.removePrefix(OBTAINIUM_REDIRECT)
                trimmed.startsWith(OBTAINIUM_REDIRECT) -> Uri.parse(trimmed).getQueryParameter("r").orEmpty()
                else -> trimmed
            }
            if (link.startsWith("obtainium://")) {
                val uri = Uri.parse(link)
                val data = uri.getQueryParameter("url") ?: uri.path.orEmpty().removePrefix("/")
                when (uri.host) {
                    "add" -> listOf(GitHubRepository.parse(data))
                    "app", "apps" -> obtainiumRepositories(parseJson(data))
                    else -> listOf(null)
                }
            } else {
                listOf(GitHubRepository.parse(link))
            }
        }
    }
    val repositories = candidates.filterNotNull().distinctBy { it.id }
    return RepositoryImport(repositories, candidates.size - repositories.size, title)
}

private fun parseJson(text: String): JsonElement? = try {
    Json.parseToJsonElement(text)
} catch (_: SerializationException) {
    null
}

private fun obtainiumRepositories(root: JsonElement?): List<GitHubRepository?> {
    val apps = when (root) {
        is JsonArray -> root
        is JsonObject -> root["apps"] as? JsonArray ?: listOf(root)
        else -> return listOf(null)
    }
    return apps.map { app ->
        val url = ((app as? JsonObject)?.get("url") as? JsonPrimitive)?.content
        url?.let(GitHubRepository::parse)
    }
}