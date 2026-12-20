package com.health.openscale.sync.core.sync

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import okio.Buffer

class DriveSyncTest {
    @Test
    fun reconcile_skipsMatchingHashAndOnlyUsesAppDataFolder() = runTest {
        val archive = DriveArchive.encode(
            DriveArchive.Key(2, "builtin.body", 2025),
            listOf(DriveArchive.Entry(1, 1L, emptyList()))
        )
        val requests = mutableListOf<Request>()
        val sync = DriveSync(recordingClient(requests) { request ->
            """{"files":[{"id":"remote","name":"${archive.fileName}","appProperties":{"contentHash":"${archive.contentHash}"}}]}"""
        }, { "token" }, "https://drive.example")

        val result = sync.reconcile(listOf(archive))

        assertEquals(DriveSync.ReconcileResult(0, 0, 1), result)
        assertEquals(1, requests.size)
        assertEquals("appDataFolder", requests.single().url.queryParameter("spaces"))
        assertEquals("Bearer token", requests.single().header("Authorization"))
        assertTrue(requests.single().url.queryParameter("q")!!.contains("openscale-"))
    }

    @Test
    fun reconcile_createsAndUpdatesCompressedArchives() = runTest {
        val create = DriveArchive.encode(DriveArchive.Key(1, "builtin.body", 2024), listOf(DriveArchive.Entry(1, 1L, emptyList())))
        val update = DriveArchive.encode(DriveArchive.Key(1, "builtin.body", 2025), listOf(DriveArchive.Entry(2, 2L, emptyList())))
        val requests = mutableListOf<Request>()
        val sync = DriveSync(recordingClient(requests) { request ->
            if (request.method == "GET") """{"files":[{"id":"old","name":"${update.fileName}","appProperties":{"contentHash":"old"}}]}"""
            else "{}"
        }, { "token" }, "https://drive.example")

        val result = sync.reconcile(listOf(create, update))

        assertEquals(DriveSync.ReconcileResult(1, 1, 0), result)
        assertEquals(listOf("GET", "POST", "PATCH"), requests.map { it.method })
        assertTrue(requests.drop(1).all { it.body!!.contentType().toString().startsWith("multipart/related") })
        val uploaded = requests[1].body!!.let { Buffer().also(it::writeTo).readByteArray() }
        assertTrue(uploaded.count() < create.compressed.count() + 2048)
        assertEquals("appDataFolder", requests[0].url.queryParameter("spaces"))
    }

    @Test
    fun reconcile_replacesMissingUserPartitionWithEmptyArchive() = runTest {
        val requests = mutableListOf<Request>()
        val sync = DriveSync(recordingClient(requests) { request ->
            if (request.method == "GET") """{"files":[{"id":"old","name":"openscale-u2-builtin.body-2024.json.gz","appProperties":{"contentHash":"old"}}]}"""
            else "{}"
        }, { "token" }, "https://drive.example")

        val result = sync.reconcile(emptyList(), setOf(2))

        assertEquals(DriveSync.ReconcileResult(0, 1, 0), result)
        assertEquals(listOf("GET", "PATCH"), requests.map { it.method })
    }

    private fun recordingClient(
        requests: MutableList<Request>,
        response: (Request) -> String
    ): OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests += request
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(response(request).toResponseBody())
            .build()
    }.build()
}
