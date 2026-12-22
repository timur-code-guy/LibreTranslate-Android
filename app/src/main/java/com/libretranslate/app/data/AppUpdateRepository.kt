package com.libretranslate.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL

data class AppUpdate(
    val version: String,
    val releaseNotes: String,
    val downloadUrl: String
)

class AppUpdateRepository {
    suspend fun latest(currentVersion: String): AppUpdate? = withContext(Dispatchers.IO) {
        val connection = (URL("https://api.github.com/repos/timur-code-guy/LibreTranslate-Android/releases/latest").openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "LibreTranslate-Android")
        }
        try {
            check(connection.responseCode == HttpURLConnection.HTTP_OK) { "Could not check for updates" }
            val release = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            val version = release.optString("tag_name").removePrefix("v")
            val assetList = release.optJSONArray("assets") ?: return@withContext null
            val apk = (0 until assetList.length()).asSequence()
                .map { assetList.getJSONObject(it) }
                .firstOrNull { it.optString("name") == "release.apk" }
                ?: return@withContext null
            if (compareVersions(version, currentVersion) <= 0) return@withContext null
            AppUpdate(version, release.optString("body"), apk.getString("browser_download_url"))
        } finally {
            connection.disconnect()
        }
    }

    suspend fun download(update: AppUpdate, destination: File) = withContext(Dispatchers.IO) {
        check(update.downloadUrl.startsWith("https://github.com/")) { "Invalid update download URL" }
        destination.parentFile?.mkdirs()
        val connection = (URL(update.downloadUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "LibreTranslate-Android")
        }
        try {
            check(connection.responseCode == HttpURLConnection.HTTP_OK) { "Could not download the update" }
            connection.inputStream.use { input -> destination.outputStream().use { output -> input.copyTo(output) } }
            check(destination.length() > 0) { "Downloaded update is empty" }
            FileInputStream(destination).use { input ->
                check(input.read() == 0x50 && input.read() == 0x4B) { "Downloaded file is not an APK archive" }
            }
        } catch (exception: Exception) {
            destination.delete()
            throw exception
        } finally {
            connection.disconnect()
        }
    }

    private fun compareVersions(first: String, second: String): Int {
        val firstParts = first.split('.').map { it.toIntOrNull() ?: 0 }
        val secondParts = second.split('.').map { it.toIntOrNull() ?: 0 }
        for (index in 0 until maxOf(firstParts.size, secondParts.size)) {
            val comparison = (firstParts.getOrElse(index) { 0 }).compareTo(secondParts.getOrElse(index) { 0 })
            if (comparison != 0) return comparison
        }
        return 0
    }
}
