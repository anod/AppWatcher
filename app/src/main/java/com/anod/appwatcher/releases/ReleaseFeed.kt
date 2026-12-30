package com.anod.appwatcher.releases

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

internal data class FeedRelease(val tag: String, val updated: Instant, val notes: String)

internal class ReleaseFeedHttpException(val statusCode: Int) : IOException("Release feed HTTP $statusCode")

// GitLab redirects a path in a different case to the project's canonical path.
internal class ReleaseFeedMovedException(val repository: ReleaseRepository) : IOException("Release feed moved")

internal fun interface ReleaseFeed {
    suspend fun load(repository: ReleaseRepository): List<FeedRelease>
}

internal class AtomReleaseFeed(client: OkHttpClient, cache: Cache) : ReleaseFeed {
    private val http = client.newBuilder().cache(cache).followRedirects(false).callTimeout(20, TimeUnit.SECONDS).build()

    override suspend fun load(repository: ReleaseRepository): List<FeedRelease> = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder().url(repository.feedUrl).header("Accept", "application/atom+xml").build()
        val call = http.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) {
                continuation.resumeWith(runCatching { response.use { readFeed(it, repository) } })
            }
        })
    }

    private fun readFeed(response: Response, repository: ReleaseRepository): List<FeedRelease> {
        if (response.isRedirect) movedRepository(response, repository)?.let { throw ReleaseFeedMovedException(it) }
        if (!response.isSuccessful) throw ReleaseFeedHttpException(response.code)
        if (response.body.source().request(4L * 1024 * 1024 + 1)) throw IOException("Release feed too large")
        return parseReleases(response.body.byteStream(), repository.host)
    }

    // Only accept a case change of the same GitLab project. Anything else stays an HTTP failure.
    private fun movedRepository(response: Response, repository: ReleaseRepository): ReleaseRepository? {
        if (repository.host != ReleaseHost.GitLab) return null
        val location = response.header("Location")?.let(response.request.url::resolve) ?: return null
        val moved = ReleaseRepository.parse(location.toString()) ?: return null
        return moved.takeIf {
            it.host == repository.host && it.name != repository.name && it.name.equals(repository.name, ignoreCase = true)
        }
    }
}

private const val ATOM = "http://www.w3.org/2005/Atom"
private val gitHubReleaseId = Regex("""tag:github\.com,2008:Repository/\d+/(.+)""")
private val gitLabReleaseId = Regex("""https://gitlab\.com/.+/-/releases/([^/?#]+)""")

private fun ReleaseHost.releaseTag(id: String): String? = when (this) {
    ReleaseHost.GitHub -> gitHubReleaseId.matchEntire(id)?.groupValues?.get(1)
    ReleaseHost.GitLab -> gitLabReleaseId.matchEntire(id)?.groupValues?.get(1)?.let(Uri::decode)
}

// Release feeds order entries by release, not by <updated> (edits also change that timestamp).
internal fun parseReleases(input: InputStream, host: ReleaseHost = ReleaseHost.GitHub): List<FeedRelease> {
    val parser = Xml.newPullParser()
    val releases = mutableListOf<FeedRelease>()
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
        throw IOException("Invalid release feed", e)
    } catch (e: DateTimeParseException) {
        throw IOException("Invalid release date", e)
    }
    if (!foundFeed) throw IOException("Missing release feed")
    return releases.distinctBy { it.tag }
}

private fun XmlPullParser.readRelease(host: ReleaseHost): FeedRelease {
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
    return FeedRelease(
        tag = tag ?: throw IOException("Missing release tag"),
        updated = updated ?: throw IOException("Missing release date"),
        notes = notes
    )
}