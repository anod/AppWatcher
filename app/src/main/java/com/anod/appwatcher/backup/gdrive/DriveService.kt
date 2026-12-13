// Copyright (c) 2019. Alex Gavrishev
package com.anod.appwatcher.backup.gdrive

import android.content.Intent
import com.google.android.gms.auth.UserRecoverableAuthException
import com.google.api.client.googleapis.extensions.android.gms.auth.UserRecoverableAuthIOException
import com.google.api.client.http.HttpRequestInitializer
import com.google.api.client.http.InputStreamContent
import com.google.api.client.http.javanet.ConnectionFactory
import com.google.api.client.http.javanet.DefaultConnectionFactory
import com.google.api.client.http.javanet.NetHttpTransport
import com.google.api.client.json.gson.GsonFactory
import com.google.api.services.drive.Drive
import com.google.api.services.drive.model.File
import com.google.api.services.drive.model.FileList
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible

sealed class GDriveSpace(val name: String) {
    object Drive : GDriveSpace("drive")
    object AppData : GDriveSpace("appDataFolder")
    object Photos : GDriveSpace("photos")
}

class DriveService(credential: HttpRequestInitializer, private val appName: String) {

    companion object {
        private const val CONNECT_TIMEOUT_MILLIS = 20_000
        private const val READ_TIMEOUT_MILLIS = 20_000
        private const val WRITE_TIMEOUT_MILLIS = 60_000

        /**
         * Bounds stalled connects, reads and uploads; google-http-client never times out body writes
         * by default.
         */
        private fun boundedRequests(credential: HttpRequestInitializer) = HttpRequestInitializer { request ->
            credential.initialize(request)
            request.setConnectTimeout(CONNECT_TIMEOUT_MILLIS)
                .setReadTimeout(READ_TIMEOUT_MILLIS)
                .setWriteTimeout(WRITE_TIMEOUT_MILLIS)
        }

        fun extractUserRecoverableException(e: Exception): UserRecoverableAuthException? = if (e is UserRecoverableAuthIOException) {
            e.cause
        } else {
            e as? UserRecoverableAuthException
        }
    }

    private val requests = boundedRequests(credential)
    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    /**
     * Runs one blocking Drive call on the service thread. Socket I/O, JSON parsing and gzip decoding
     * ignore interrupts, so cancelling the call also disconnects the connections it opened. The call
     * then fails with an IOException, which is reported as the cancellation that caused it.
     * Failed calls disconnect too: after a write timeout, google-http-client leaves its writer
     * blocked on the socket.
     */
    private suspend fun <T> execute(request: (Drive) -> T): T {
        val connections = CallConnections(DefaultConnectionFactory())
        val drive = Drive.Builder(NetHttpTransport.Builder().setConnectionFactory(connections).build(), GsonFactory.getDefaultInstance(), requests)
            .setApplicationName(appName)
            .build()
        return try {
            coroutineScope {
                val call = async(dispatcher) {
                    runInterruptible {
                        try {
                            request(drive).also { connections.finish() }
                        } catch (e: Throwable) {
                            connections.abort()
                            throw e
                        }
                    }
                }
                try {
                    call.await()
                } catch (e: CancellationException) {
                    connections.abort()
                    throw e
                }
            }
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            throw e
        }
    }

    /**
     * Creates a text file in the user's My Drive folder and returns its file ID.
     */
    suspend fun createFile(name: String, mimeType: String, space: GDriveSpace): String = execute { drive ->
        val metadata = File()
//                .setSpaces(listOf(space.name))
            .setParents(listOf(space.name))
            .setMimeType(mimeType)
            .setName(name)
        val googleFile = drive.files().create(metadata).execute()
            ?: throw IOException("Null result when requesting file creation.")
        googleFile.id
    }

    /**
     * Copies the contents of the file identified by `fileId` to [outputStream].
     */
    suspend fun readFile(fileId: String, outputStream: OutputStream) = execute { drive ->
        val response = drive.files()[fileId].executeMedia()
        val reader = response.content.bufferedReader()
        try {
            val writer = outputStream.bufferedWriter()
            reader.copyTo(writer)
            writer.flush()
            reader.close()
        } catch (e: Throwable) {
            // Closing gzip content drains the rest of the download, so disconnect first.
            runCatching { response.disconnect() }
            runCatching { reader.close() }
            throw e
        }
    }

    /**
     * Updates the file identified by `fileId` with the given `name` and `content`.
     */
    suspend fun saveFile(fileId: String, contentType: String, content: InputStream): Any? = execute { drive ->
        drive.files()
            .update(fileId, File(), InputStreamContent(contentType, content))
            .execute()
    }

    /**
     * Returns a [FileList] containing all the visible files in the user's My Drive.
     *
     *
     * The returned list will only contain files visible to this app, i.e. those which were
     * created by this app. To perform operations on files not created by the app, the project must
     * request Drive Full Scope in the [Google
     * Developer's Console](https://play.google.com/apps/publish) and be submitted to Google for verification.
     */
    suspend fun queryAppDataFiles(
        orderBy: String,
        mimeType: String,
        name: String,
        space: GDriveSpace
    ): FileList = execute { drive ->
        val query = "mimeType = '$mimeType' and name = '$name'"
        drive
            .files()
            .list()
            .setOrderBy(orderBy)
            .setQ(query)
            .setSpaces(space.name)
            .execute()
    }

    /**
     * Returns an [Intent] for opening the Storage Access Framework file picker.
     */
    fun createFilePickerIntent(): Intent {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
        intent.addCategory(Intent.CATEGORY_OPENABLE)
        intent.type = "text/plain"
        return intent
    }

    /**
     * Opens the file at the `uri` returned by a Storage Access Framework [Intent]
     * created by [.createFilePickerIntent] using the given `contentResolver`.
     */
//    fun openFileUsingStorageAccessFramework(contentResolver: ContentResolver, uri: Uri?): Task<Pair<String?, String?>> {
//        return Tasks.call(executor, Callable {
//            // Retrieve the document's display name from its metadata.
//            var name: String? = null
//            contentResolver.query(uri!!, null, null, null, null).use { cursor ->
//                name = if (cursor != null && cursor.moveToFirst()) {
//                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
//                    cursor.getString(nameIndex)
//                } else {
//                    throw IOException("Empty cursor returned for file.")
//                }
//            }
//            // Read the document's contents as a String.
//            var content: String? = null
//            contentResolver.openInputStream(uri).use { `is` ->
//                BufferedReader(InputStreamReader(`is`)).use { reader ->
//                    val stringBuilder = StringBuilder()
//                    var line: String?
//                    while (reader.readLine().also { line = it } != null) {
//                        stringBuilder.append(line)
//                    }
//                    content = stringBuilder.toString()
//                }
//            }
//            Pair.create<String?, String?>(name, content)
//        })
//    }
}

/** Connections opened by one Drive call, so a failed or cancelled call can disconnect them. */
private class CallConnections(private val delegate: ConnectionFactory) : ConnectionFactory {
    private val open = mutableListOf<HttpURLConnection>()
    private var closed = false

    override fun openConnection(url: URL): HttpURLConnection = synchronized(this) {
        if (closed) throw InterruptedIOException("Drive call is over")
        delegate.openConnection(url).also { open += it }
    }

    /** Ends a successful call and leaves its connections alone, since they may be pooled for reuse. */
    fun finish() {
        close()
    }

    /** Ends a failed or cancelled call: disconnecting fails reads and writes still blocked on its sockets. */
    fun abort() {
        close().forEach { it.disconnect() }
    }

    private fun close(): List<HttpURLConnection> = synchronized(this) {
        closed = true
        open.toList().also { open.clear() }
    }
}