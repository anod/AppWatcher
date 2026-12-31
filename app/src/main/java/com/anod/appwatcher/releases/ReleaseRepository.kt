package com.anod.appwatcher.releases

import android.net.Uri
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Release feed ids have a host prefix. A colon cannot occur in an Android package name.
// Keep the ids stable across backups.
internal const val RELEASE_FEED_GLOB = "*:*"

internal enum class ReleaseHost(val label: String, val prefix: String, val baseUrl: String) {
    GitHub("GitHub", "github:", "https://github.com/"),
    GitLab("GitLab", "gitlab:", "https://gitlab.com/")
}

internal class ReleaseRepository private constructor(val host: ReleaseHost, val name: String) {
    // GitLab redirects paths with a different case, and feed requests do not follow redirects.
    val id = host.prefix + if (host == ReleaseHost.GitHub) name.lowercase() else name
    val owner = name.substringBefore('/')
    val releasesUrl = when (host) {
        ReleaseHost.GitHub -> "${host.baseUrl}$name/releases"
        ReleaseHost.GitLab -> "${host.baseUrl}$name/-/releases"
    }
    val feedUrl = when (host) {
        ReleaseHost.GitHub -> "${host.baseUrl}${name.lowercase()}/releases.atom"
        ReleaseHost.GitLab -> "$releasesUrl.atom"
    }
    val iconUrl = when (host) {
        ReleaseHost.GitHub -> "${host.baseUrl}$owner.png?size=128"
        ReleaseHost.GitLab -> "${host.baseUrl}api/v4/projects/${Uri.encode(name)}/avatar"
    }

    // Input that parses back to this repository, for navigation and shared text.
    val reference = when (host) {
        ReleaseHost.GitHub -> name
        ReleaseHost.GitLab -> host.baseUrl + name
    }

    fun releaseUrl(tag: String): String = when {
        tag.isEmpty() -> releasesUrl
        host == ReleaseHost.GitHub -> "$releasesUrl/tag/${Uri.encode(tag)}"
        else -> "$releasesUrl/${Uri.encode(tag)}"
    }

    companion object {
        fun fromId(id: String): ReleaseRepository? = when {
            id.startsWith(ReleaseHost.GitHub.prefix) -> parse(id.removePrefix(ReleaseHost.GitHub.prefix))
            id.startsWith(ReleaseHost.GitLab.prefix) -> parse(ReleaseHost.GitLab.baseUrl + id.removePrefix(ReleaseHost.GitLab.prefix))
            else -> null
        }

        private val repository = Regex(
            """(?:https://github\.com/)?([a-zA-Z0-9-]{1,39})/([a-zA-Z0-9_.-]{1,100})(?:/releases(?:\.atom|/latest|/tag/[^?#]+)?)?/?""",
            RegexOption.IGNORE_CASE
        )

        // A project can be nested in subgroups. GitLab separates project pages with "/-/".
        private val gitLabProject = Regex(
            """https://gitlab\.com/((?:[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,254}/){1,20}[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,254})(?:/-/(?:releases(?:\.atom|/[^?#]+)?|tags(?:/[^?#]+)?))?/?""",
            RegexOption.IGNORE_CASE
        )

        fun parse(input: String): ReleaseRepository? {
            val text = input.trim()
            if (text.startsWith(ReleaseHost.GitLab.baseUrl, ignoreCase = true)) return parseGitLab(text)
            val url = text.startsWith("https://github.com/", ignoreCase = true)
            val path = if (url) text.substringBefore('?').substringBefore('#').removeSuffix(".git") else text
            val match = repository.matchEntire(path) ?: return null
            val (owner, repo) = match.destructured
            if (repo == "." || repo == "..") return null
            return ReleaseRepository(ReleaseHost.GitHub, "$owner/$repo")
        }

        private fun parseGitLab(url: String): ReleaseRepository? {
            val path = url.substringBefore('?').substringBefore('#').removeSuffix(".git")
            val name = gitLabProject.matchEntire(path)?.groupValues?.get(1) ?: return null
            if (name.split('/').any { it.endsWith('.') || it.endsWith(".atom") || it.endsWith(".git") }) return null
            return ReleaseRepository(ReleaseHost.GitLab, name)
        }
    }
}

// Categories are keyed by repository id. Colors are keyed by category name.
internal data class RepositoryImport(
    val repositories: List<ReleaseRepository>,
    val skipped: List<SkippedImport>,
    val title: String?,
    val categories: Map<String, List<String>>,
    val categoryColors: Map<String, Int>
)

// An entry that cannot be added: a repeat of a listed repository, or an unsupported source.
internal data class SkippedImport(val name: String, val source: String, val duplicateOf: ReleaseRepository?)

private sealed interface ImportEntry {
    val name: String
    val source: String

    class Found(val repository: ReleaseRepository, val categories: List<String>, override val name: String, override val source: String) : ImportEntry
    class Unsupported(override val name: String, override val source: String) : ImportEntry
}

// Recognize even malformed exports and links before they can reach Play search.
internal fun isRepositoryInput(text: String): Boolean =
    text.startsWith("{") || text.startsWith("[") || text.lineSequence().any {
        val line = it.trim()
        line.startsWith("obtainium:", ignoreCase = true) ||
            line.startsWith("https://apps.obtainium.imranr.dev/", ignoreCase = true) ||
            line.startsWith("https://github.com/", ignoreCase = true) ||
            line.startsWith(ReleaseHost.GitLab.baseUrl, ignoreCase = true) ||
            ReleaseRepository.parse(line) != null
    }

private const val OBTAINIUM_REDIRECT = "https://apps.obtainium.imranr.dev/redirect?r="

internal fun parseRepositories(input: String): RepositoryImport {
    val text = input.trim()
    var title: String? = null
    var categoryColors: Map<String, Int> = emptyMap()
    val candidates = if (text.startsWith("{") || text.startsWith("[")) {
        val root = parseJson(text)
        title = (root as? JsonObject)?.let { obj ->
            listOf("title", "name").firstNotNullOfOrNull { key ->
                (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
            }
        }
        categoryColors = obtainiumCategoryColors(root)
        obtainiumRepositories(root, text)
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
                    "add" -> listOf(linkEntry(data))
                    "app", "apps" -> obtainiumRepositories(parseJson(data), trimmed)
                    else -> listOf(ImportEntry.Unsupported(trimmed, trimmed))
                }
            } else {
                listOf(linkEntry(link))
            }
        }
    }
    val found = candidates.filterIsInstance<ImportEntry.Found>()
    val firstById = found.distinctBy { it.repository.id }.associateBy { it.repository.id }
    val repositories = firstById.values.map { it.repository }
    val skipped = candidates.mapNotNull { entry ->
        when (entry) {
            is ImportEntry.Unsupported -> SkippedImport(entry.name, entry.source, duplicateOf = null)
            is ImportEntry.Found -> {
                val first = firstById.getValue(entry.repository.id)
                if (first === entry) null else SkippedImport(entry.name, entry.source, duplicateOf = first.repository)
            }
        }
    }
    val categories = found.groupBy { it.repository.id }
        .mapValues { (_, same) -> same.flatMap { it.categories }.distinctBy { it.lowercase() } }
        .filterValues { it.isNotEmpty() }
    return RepositoryImport(repositories, skipped, title, categories, categoryColors)
}

private fun linkEntry(link: String): ImportEntry = ReleaseRepository.parse(link)
    ?.let { ImportEntry.Found(it, emptyList(), it.name, link) }
    ?: ImportEntry.Unsupported(link, link)

private fun parseJson(text: String): JsonElement? = try {
    Json.parseToJsonElement(text)
} catch (_: SerializationException) {
    null
}

private fun obtainiumRepositories(root: JsonElement?, input: String): List<ImportEntry> {
    val apps = when (root) {
        is JsonArray -> root
        is JsonObject -> root["apps"] as? JsonArray ?: listOf(root)
        else -> return listOf(ImportEntry.Unsupported(input.take(MAX_SKIPPED_NAME), ""))
    }
    return apps.map { app ->
        val obj = app as? JsonObject
        val url = (obj?.get("url") as? JsonPrimitive)?.content.orEmpty()
        val name = (obj?.get("name") as? JsonPrimitive)?.content?.trim()?.takeIf(String::isNotEmpty) ?: url
        val repository = ReleaseRepository.parse(url)
        if (repository == null) {
            ImportEntry.Unsupported(name.ifEmpty { app.toString().take(MAX_SKIPPED_NAME) }, url)
        } else {
            ImportEntry.Found(repository, obtainiumCategories(obj?.get("categories")), name, url)
        }
    }
}

private const val MAX_SKIPPED_NAME = 80

private fun obtainiumCategories(element: JsonElement?): List<String> =
    (element as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content?.trim()?.takeIf(String::isNotEmpty) }

// Obtainium stores category colors in settings as a JSON-encoded string of name to ARGB value.
private fun obtainiumCategoryColors(root: JsonElement?): Map<String, Int> {
    val stored = ((root as? JsonObject)?.get("settings") as? JsonObject)?.get("categories")
    val colors = when (stored) {
        is JsonObject -> stored
        is JsonPrimitive -> if (stored.isString) parseJson(stored.content) as? JsonObject else null
        else -> null
    }
    return colors.orEmpty().mapNotNull { (name, value) ->
        (value as? JsonPrimitive)?.content?.toLongOrNull()?.let { name.trim() to it.toInt() }
    }.toMap()
}