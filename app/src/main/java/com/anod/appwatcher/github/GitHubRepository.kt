package com.anod.appwatcher.github

import android.net.Uri
import com.anod.appwatcher.database.entities.App
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// A slash cannot occur in an Android package name. Keep both watchlist keys stable across backups.
internal const val GITHUB_PREFIX = "github:"

internal val App.isGitHub: Boolean get() = appId.startsWith(GITHUB_PREFIX)

internal class GitHubRepository private constructor(val name: String) {
    val id = GITHUB_PREFIX + name.lowercase()
    val releasesUrl = "https://github.com/$name/releases"
    val feedUrl = "https://github.com/${name.lowercase()}/releases.atom"

    fun releaseUrl(tag: String): String = if (tag.isEmpty()) releasesUrl else "$releasesUrl/tag/${Uri.encode(tag)}"

    companion object {
        private val repository = Regex(
            """(?:https://github\.com/)?([a-zA-Z0-9-]{1,39})/([a-zA-Z0-9_.-]{1,100})(?:/releases(?:\.atom|/tag/[^?#]+)?)?/?""",
            RegexOption.IGNORE_CASE
        )

        fun parse(input: String): GitHubRepository? {
            val match = repository.matchEntire(input.trim()) ?: return null
            val (owner, repo) = match.destructured
            if (repo == "." || repo == "..") return null
            return GitHubRepository("$owner/$repo")
        }
    }
}

internal val App.gitHubReleaseUrl: String?
    get() = if (isGitHub) GitHubRepository.parse(appId.removePrefix(GITHUB_PREFIX))?.releaseUrl(versionName) else null

internal data class RepositoryImport(val repositories: List<GitHubRepository>, val skipped: Int)

// Recognize even malformed exports and links before they can reach Play search.
internal fun isRepositoryInput(text: String): Boolean =
    text.startsWith("{") || text.startsWith("[") || text.lineSequence().any {
        val line = it.trim()
        line.startsWith("obtainium:", ignoreCase = true) ||
            line.startsWith("https://apps.obtainium.imranr.dev/", ignoreCase = true) ||
            line.startsWith("https://github.com/", ignoreCase = true) ||
            GitHubRepository.parse(line) != null
    }

internal fun sharedRepositories(text: String): String? =
    if (isRepositoryInput(text)) parseRepositories(text).repositories.joinToString("\n") { it.name } else null

private const val OBTAINIUM_REDIRECT = "https://apps.obtainium.imranr.dev/redirect?r="

internal fun parseRepositories(input: String): RepositoryImport {
    val text = input.trim()
    val candidates = if (text.startsWith("{") || text.startsWith("[")) {
        obtainiumRepositories(text)
    } else {
        text.lines().filterNot { it.isBlank() }.flatMap { line ->
            val link = line.trim().removePrefix(OBTAINIUM_REDIRECT)
            if (link.startsWith("obtainium://")) {
                val uri = Uri.parse(link)
                val data = uri.getQueryParameter("url") ?: uri.path.orEmpty().removePrefix("/")
                when (uri.host) {
                    "add" -> listOf(GitHubRepository.parse(data))
                    "app", "apps" -> obtainiumRepositories(data)
                    else -> listOf(null)
                }
            } else {
                listOf(GitHubRepository.parse(link))
            }
        }
    }
    val repositories = candidates.filterNotNull().distinctBy { it.id }
    return RepositoryImport(repositories, candidates.size - repositories.size)
}

private fun obtainiumRepositories(text: String): List<GitHubRepository?> {
    val root = try {
        Json.parseToJsonElement(text)
    } catch (_: SerializationException) {
        return listOf(null)
    }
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