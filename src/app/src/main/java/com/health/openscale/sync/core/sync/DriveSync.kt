package com.health.openscale.sync.core.sync

import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

class DriveSync(
    private val client: OkHttpClient,
    private val accessTokenProvider: () -> String?,
    private val baseUrl: String = "https://www.googleapis.com"
) {
    private val gson = Gson()

    data class RemoteFile(
        val id: String,
        val name: String,
        val contentHash: String?
    )

    data class ReconcileResult(val created: Int, val updated: Int, val unchanged: Int)

    suspend fun listArchives(): List<RemoteFile> = withContext(Dispatchers.IO) {
        val result = mutableListOf<RemoteFile>()
        var pageToken: String? = null
        do {
            val url = StringBuilder("$baseUrl/drive/v3/files")
                .append("?spaces=appDataFolder")
                .append("&fields=nextPageToken%2Cfiles(id%2Cname%2CappProperties)")
                .append("&q=" + encode("name contains 'openscale-' and name contains '.json.gz'"))
                .append("&pageSize=1000")
            if (pageToken != null) url.append("&pageToken=").append(encode(pageToken))
            val body = execute(request(url.toString()))
            val json = gson.fromJson(body, JsonObject::class.java)
            json.getAsJsonArray("files")?.forEach { item ->
                val file = item.asJsonObject
                result += RemoteFile(
                    file.get("id").asString,
                    file.get("name").asString,
                    file.getAsJsonObject("appProperties")?.get("contentHash")?.asString
                )
            }
            pageToken = json.get("nextPageToken")?.takeUnless { it.isJsonNull }?.asString
        } while (pageToken != null)
        result
    }

    suspend fun reconcile(
        archives: List<DriveArchive.Encoded>,
        removeMissingForUsers: Set<Int> = emptySet()
    ): ReconcileResult = withContext(Dispatchers.IO) {
        val current = archives.associateBy { it.fileName }
        val remote = listArchives().associateBy { it.name }
        val tombstones = remote.values.mapNotNull { file ->
            val match = FILE_NAME.find(file.name) ?: return@mapNotNull null
            val userId = match.groupValues[1].toInt()
            if (userId !in removeMissingForUsers || file.name in current) return@mapNotNull null
            val key = DriveArchive.Key(userId, match.groupValues[2], match.groupValues[3].toInt())
            DriveArchive.encode(key, emptyList())
        }
        var created = 0
        var updated = 0
        var unchanged = 0
        (archives + tombstones).forEach { archive ->
            val existing = remote[archive.fileName]
            when {
                existing == null -> {
                    create(archive)
                    created++
                }
                existing.contentHash != archive.contentHash -> {
                    update(existing.id, archive)
                    updated++
                }
                else -> unchanged++
            }
        }
        ReconcileResult(created, updated, unchanged)
    }

    suspend fun downloadArchives(): List<DriveArchive.Payload> = withContext(Dispatchers.IO) {
        listArchives().sortedBy { it.name }.map { file ->
            DriveArchive.decode(executeBytes(request("$baseUrl/drive/v3/files/${file.id}?alt=media")))
        }
    }

    private fun create(archive: DriveArchive.Encoded) {
        val metadata = gson.toJson(mapOf(
            "name" to archive.fileName,
            "parents" to listOf("appDataFolder"),
            "mimeType" to DriveArchive.MIME_TYPE,
            "appProperties" to mapOf("contentHash" to archive.contentHash, "formatVersion" to "1")
        )).toRequestBody(JSON_MEDIA_TYPE)
        val request = authorized(
            Request.Builder()
                .url("$baseUrl/upload/drive/v3/files?uploadType=multipart")
                .post(driveMultipart(metadata, archive))
        )
        execute(request.build())
    }

    private fun update(fileId: String, archive: DriveArchive.Encoded) {
        val metadata = gson.toJson(mapOf(
            "name" to archive.fileName,
            "mimeType" to DriveArchive.MIME_TYPE,
            "appProperties" to mapOf("contentHash" to archive.contentHash, "formatVersion" to "1")
        )).toRequestBody(JSON_MEDIA_TYPE)
        val request = authorized(
            Request.Builder()
                .url("$baseUrl/upload/drive/v3/files/${encode(fileId)}?uploadType=multipart")
                .patch(driveMultipart(metadata, archive))
        )
        execute(request.build())
    }

    private fun request(url: String): Request = authorized(Request.Builder().url(url).get()).build()

    private fun authorized(builder: Request.Builder): Request.Builder {
        val token = accessTokenProvider()?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Google Drive is not connected")
        return builder.header("Authorization", "Bearer $token")
    }

    private fun execute(request: Request): String =
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Google Drive request failed: ${response.code} ${response.body.string()}")
            response.body.string()
        }

    private fun executeBytes(request: Request): ByteArray = client.newCall(request).execute().use { response ->
        if (!response.isSuccessful) throw IOException("Google Drive request failed: ${response.code} ${response.body.string()}")
        response.body.bytes()
    }

    private fun driveMultipart(metadata: okhttp3.RequestBody, archive: DriveArchive.Encoded): okhttp3.RequestBody =
        okhttp3.MultipartBody.Builder("drive-appdata-boundary")
            .setType("multipart/related".toMediaType())
            .addPart(okhttp3.MultipartBody.Part.create(metadata))
            .addPart(okhttp3.MultipartBody.Part.create(archive.compressed.toRequestBody(DriveArchive.MIME_TYPE.toMediaType())))
            .build()

    private fun encode(value: String): String = java.net.URLEncoder.encode(value, Charsets.UTF_8.name())
        .replace("+", "%20")

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=UTF-8".toMediaType()
        val FILE_NAME = Regex("openscale-u(\\d+)-(.+)-(\\d{4})\\.json\\.gz")
    }
}
