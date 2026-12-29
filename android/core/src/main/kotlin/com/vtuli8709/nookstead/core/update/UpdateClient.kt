package com.vtuli8709.nookstead.core.update

import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.Reader
import java.net.HttpURLConnection
import java.net.URL

/**
 * Fetches the app-update manifest and APK from a static update folder
 * (`android.json` + the APK it names). The same generic-feed idea as the
 * desktop updater, so one folder can serve every app.
 */
class UpdateClient(
    private val connectTimeoutMs: Int = 8_000,
    private val readTimeoutMs: Int = 30_000
) {
    fun fetchManifest(baseUrl: String): UpdateManifest {
        val base = baseUrl.trim().trimEnd('/')
        if (base.isEmpty()) throw IllegalArgumentException("No update source configured")
        val text = getText("$base/android.json")
        val manifest = UpdateManifest.parse(text)
        if (!manifest.isComplete) throw IOException("The update feed has no version or APK")
        return manifest
    }

    /** Downloads the APK into [destinationDir] and returns the file. */
    fun downloadApk(baseUrl: String, manifest: UpdateManifest, destinationDir: File): File {
        val base = baseUrl.trim().trimEnd('/')
        val name = manifest.apk.substringAfterLast('/').ifEmpty { "update.apk" }
        val target = File(destinationDir, name)
        destinationDir.mkdirs()

        // The feed may name the APK either relative to the feed folder or as
        // an absolute URL (GitHub release assets are absolute).
        val apkRef = manifest.apk.trim()
        val apkUrl = if (apkRef.startsWith("http://", true) || apkRef.startsWith("https://", true)) {
            apkRef
        } else {
            "$base/" + apkRef.trimStart('/')
        }
        val connection = URL(apkUrl).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.instanceFollowRedirects = true
            connection.useCaches = false
            val status = connection.responseCode
            if (status !in 200..299) throw IOException("HTTP $status while downloading the update")
            connection.inputStream.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            return target
        } finally {
            connection.disconnect()
        }
    }

    private fun getText(url: String): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.instanceFollowRedirects = true
            connection.useCaches = false
            val status = connection.responseCode
            if (status !in 200..299) throw IOException("HTTP $status from the update source")
            return readLimited(InputStreamReader(connection.inputStream, Charsets.UTF_8))
        } finally {
            connection.disconnect()
        }
    }

    private fun readLimited(reader: Reader): String {
        val builder = StringBuilder()
        val buffer = CharArray(8 * 1024)
        while (true) {
            val read = reader.read(buffer)
            if (read < 0) break
            if (builder.length + read > MAX_MANIFEST_CHARS) throw IOException("The update feed is too large")
            builder.append(buffer, 0, read)
        }
        return builder.toString()
    }

    private companion object {
        const val MAX_MANIFEST_CHARS = 64 * 1024
    }
}
