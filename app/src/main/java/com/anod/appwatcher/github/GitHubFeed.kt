package com.anod.appwatcher.github

import android.net.Uri
import android.util.Xml
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Cache
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException

internal data class GitHubRelease(val tag: String, val updated: Instant, val notes: String)

internal class GitHubHttpException(val statusCode: Int) : IOException("GitHub HTTP $statusCode")

internal fun interface GitHubFeed {
    suspend fun load(repository: GitHubRepository): List<GitHubRelease>
}

internal class AtomGitHubFeed(client: OkHttpClient, cache: Cache) : GitHubFeed {
    private val http = client.newBuilder().cache(cache).followRedirects(false).callTimeout(20, TimeUnit.SECONDS).build()

    override suspend fun load(repository: GitHubRepository): List<GitHubRelease> = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder().url(repository.feedUrl).header("Accept", "application/atom+xml").build()
        val call = http.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) {
                continuation.resumeWith(runCatching { response.use { readFeed(it, repository.host) } })
            }
        })
    }

    private fun readFeed(response: Response, host: ReleaseHost): List<GitHubRelease> {
        if (!response.isSuccessful) throw GitHubHttpException(response.code)
        if (response.body.source().request(4L * 1024 * 1024 + 1)) throw IOException("GitHub feed too large")
        return parseReleases(response.body.byteStream(), host)
    }
}

private const val ATOM = "http://www.w3.org/2005/Atom"
private val gitHubReleaseId = Regex("""tag:github\.com,2008:Repository/\d+/(.+)""")
private val gitLabReleaseId = Regex("""https://gitlab\.com/.+/-/releases/([^/?#]+)""")

private fun ReleaseHost.releaseTag(id: String): String? = when (this) {
    ReleaseHost.GitHub -> gitHubReleaseId.matchEntire(id)?.groupValues?.get(1)
    ReleaseHost.GitLab -> gitLabReleaseId.matchEntire(id)?.groupValues?.get(1)?.let(Uri::decode)
}

// GitHub orders entries by release, not by <updated> (edits also change that timestamp).
internal fun parseReleases(input: InputStream, host: ReleaseHost = ReleaseHost.GitHub): List<GitHubRelease> {
    val parser = Xml.newPullParser()
    val releases = mutableListOf<GitHubRelease>()
    var foundFeed = false
    try {
        parser.setInput(input, "UTF-8")
        while (parser.nextToken() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.DOCDECL) throw IOException("Unexpected document type")
            if (parser.eventType != XmlPullParser.START_TAG) continue
            if (parser.depth == 1) {
                parser.require(XmlPullParser.START_TAG, ATOM, "feed")
                foundFeed = true
            }
            if (parser.depth == 2 && parser.namespace == ATOM && parser.name == "entry") {
                releases.add(parser.readRelease(host))
            }
        }
    } catch (e: XmlPullParserException) {
        throw IOException("Invalid GitHub feed", e)
    } catch (e: DateTimeParseException) {
        throw IOException("Invalid GitHub release date", e)
    }
    if (!foundFeed) throw IOException("Missing GitHub feed")
    return releases.distinctBy { it.tag }
}

private fun XmlPullParser.readRelease(host: ReleaseHost): GitHubRelease {
    var tag: String? = null
    var updated: Instant? = null
    var notes = ""
    while (next() != XmlPullParser.END_DOCUMENT) {
        if (eventType == XmlPullParser.END_TAG && depth == 2) break
        if (eventType != XmlPullParser.START_TAG || depth != 3 || namespace != ATOM) continue
        when (name) {
            "id" -> tag = host.releaseTag(nextText().trim())
            "updated" -> updated = Instant.parse(nextText().trim())
            "content" -> notes = nextText().trim().take(32_768)
        }
    }
    return GitHubRelease(
        tag = tag ?: throw IOException("Missing GitHub release tag"),
        updated = updated ?: throw IOException("Missing GitHub release date"),
        notes = notes
    )
}