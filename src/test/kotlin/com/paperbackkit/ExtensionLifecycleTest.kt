package com.paperbackkit

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ExtensionLifecycleTest {

    private fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun startServer(handler: (com.sun.net.httpserver.HttpExchange) -> Unit): Pair<HttpServer, String> {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            handler(ex)
            ex.close()
        }
        server.start()
        return server to "http://127.0.0.1:${server.address.port}"
    }

    @Test
    fun semverCompareAndMajorBump() {
        assertTrue(PaperbackVersionComparator.compare("1.0.0-alpha.4", "1.0.0-alpha.12") < 0)
        assertTrue(PaperbackVersionComparator.compare("1.0.0-alpha.12", "1.0.0") < 0)
        assertTrue(PaperbackVersionComparator.compare("1.0.0", "1.2.0") < 0)
        assertTrue(PaperbackVersionComparator.compare("1.2.0", "2.0.0") < 0)
        assertEquals(0, PaperbackVersionComparator.compare("v1.0.0", "1.0.0"))
        assertTrue(PaperbackVersionComparator.isMajorBump("1.5.0", "2.0.0"))
        assertFalse(PaperbackVersionComparator.isMajorBump("1.5.0", "1.6.0"))
    }

    @Test
    fun conditionalCachingForceRefreshAndHeadMetadata() = runBlocking {
        PaperbackRepoParser.clearRepositoryCache()
        val getCount = AtomicInteger(0)
        val sawIfNoneMatch = AtomicBoolean(false)
        val manifest = """
            {
              "builtWith": { "types": "1.0.0-alpha.94" },
              "repository": { "name": "TestRepo" },
              "sources": [
                { "id": "Demo", "name": "Demo", "version": "1.0.0", "capabilities": [1] }
              ]
            }
        """.trimIndent()

        val (server, baseUrl) = startServer { ex ->
            when (ex.requestURI.path) {
                "/repo/versioning.json" -> {
                    getCount.incrementAndGet()
                    val inm = ex.requestHeaders.getFirst("If-None-Match")
                    if (inm == "\"etag-v1\"") {
                        sawIfNoneMatch.set(true)
                        ex.sendResponseHeaders(304, -1)
                    } else {
                        val bytes = manifest.toByteArray(Charsets.UTF_8)
                        ex.responseHeaders.add("ETag", "\"etag-v1\"")
                        ex.responseHeaders.add("Last-Modified", "Wed, 01 Jan 2027 00:00:00 GMT")
                        ex.sendResponseHeaders(200, bytes.size.toLong())
                        ex.responseBody.write(bytes)
                    }
                }
                "/head-ok" -> {
                    ex.responseHeaders.add("ETag", "\"h1\"")
                    ex.responseHeaders.add("Last-Modified", "Wed, 01 Jan 2027 00:00:00 GMT")
                    ex.responseHeaders.add("Content-Length", "1234")
                    ex.sendResponseHeaders(200, -1)
                }
                "/head-405" -> ex.sendResponseHeaders(405, -1)
                "/head-501" -> ex.sendResponseHeaders(501, -1)
                else -> ex.sendResponseHeaders(404, -1)
            }
        }
        try {
            val client = OkHttpClient()
            val r1 = PaperbackRepoParser.fetchRepo("$baseUrl/repo", client)
            assertEquals("TestRepo", r1.name)
            // 2nd call hits conditional cache (304 Not Modified)
            val r2 = PaperbackRepoParser.fetchRepo("$baseUrl/repo", client)
            assertTrue("Expected If-None-Match header", sawIfNoneMatch.get())
            assertEquals(1, r2.sources.size)
            // forceRefresh bypasses cache
            val r3 = PaperbackRepoParser.fetchRepo("$baseUrl/repo", client, forceRefresh = true)
            assertEquals(1, r3.sources.size)
            assertEquals(3, getCount.get())

            // HEAD metadata + graceful 405 / 501 fallback
            val headOk = PaperbackRepoParser.fetchRemoteMetadata("$baseUrl/head-ok", client)
            assertNotNull(headOk)
            assertEquals("\"h1\"", headOk?.etag)
            assertEquals(1234L, headOk?.contentLength)
            assertNull(PaperbackRepoParser.fetchRemoteMetadata("$baseUrl/head-405", client))
            assertNull(PaperbackRepoParser.fetchRemoteMetadata("$baseUrl/head-501", client))

            // Multi-repo fetch with partial failure
            val batch = PaperbackRepoParser.fetchRepositories(
                listOf("$baseUrl/repo", "$baseUrl/missing"),
                client
            )
            assertEquals(2, batch.size)
            assertTrue(batch[0] is PaperbackBatchResult.Success)
            assertTrue(batch[1] is PaperbackBatchResult.Failure)
        } finally {
            server.stop(0)
            PaperbackRepoParser.clearRepositoryCache()
        }
    }

    @Test
    fun multiRepoHighestCompatibleVersionRebuildAndBadgeCount() = runBlocking {
        PaperbackRepoParser.clearRepositoryCache()
        val oldScript = "var source = { Demo: { v: '1.0.0' } };"
        val newHash = sha256("var source = { Demo: { v: '1.0.0-rebuild' } };")

        val repo1Json = """
            {
              "builtWith": { "types": "1.0.0" },
              "sources": [
                { "id": "Demo", "name": "Demo", "version": "1.2.0", "capabilities": [1] },
                { "id": "RebuildSrc", "name": "RebuildSrc", "version": "1.0.0", "sha256": "$newHash", "capabilities": [1] }
              ]
            }
        """.trimIndent()
        val repo2Json = """
            {
              "builtWith": { "types": "1.0.0" },
              "sources": [
                { "id": "Demo", "name": "Demo", "version": "2.0.0", "minAppVersion": "9.9.9", "capabilities": [1] }
              ]
            }
        """.trimIndent()

        val (server, baseUrl) = startServer { ex ->
            val body = when (ex.requestURI.path) {
                "/r1/versioning.json" -> repo1Json
                "/r2/versioning.json" -> repo2Json
                else -> { ex.sendResponseHeaders(404, -1); return@startServer }
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.write(bytes)
        }

        val tempDir = Files.createTempDirectory("pb-multi-upd").toFile()
        try {
            val manager = PaperbackKitManager(tempDir, OkHttpClient())
            val installedDemo = manager.installFromScript(
                PaperbackRepoSource(
                    id = "Demo", name = "Demo", version = "1.0.0",
                    apiVersion = PaperbackVersion.V0_9, repoBaseUrl = "$baseUrl/r1",
                    scriptUrl = "$baseUrl/r1/Demo/index.js"
                ),
                oldScript
            )
            val installedRebuild = manager.installFromScript(
                PaperbackRepoSource(
                    id = "RebuildSrc", name = "RebuildSrc", version = "1.0.0",
                    apiVersion = PaperbackVersion.V0_9, repoBaseUrl = "$baseUrl/r1",
                    scriptUrl = "$baseUrl/r1/RebuildSrc/index.js"
                ),
                oldScript
            )

            // Overload accepting caller-provided list + compatibility filter
            val updates = manager.checkForUpdates(
                installed = listOf(installedDemo, installedRebuild),
                repoUrls = listOf("$baseUrl/r1", "$baseUrl/r2"),
                forceRefresh = true,
                compatibility = PaperbackCompatibilityConfig(appVersion = "1.0.0")
            )
            assertEquals(2, updates.badgeCount)
            val demoUpd = updates.first { it.installed.source.id == "Demo" }
            assertEquals("1.2.0", demoUpd.newVersion) // 2.0.0 filtered out by minAppVersion
            assertFalse(demoUpd.isBreakingChange)
            val rebuildUpd = updates.first { it.installed.source.id == "RebuildSrc" }
            assertTrue(rebuildUpd.isRebuild)
            assertEquals("1.0.0", rebuildUpd.newVersion)
        } finally {
            server.stop(0)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun atomicResume416ChecksumRetrySizeGuardAndRollback() = runBlocking {
        val scriptV1 = "var source = { Demo: { v: '1.0.0' } };"
        val scriptV2 = "var source = { Demo: { v: '2.0.0' } };"
        val scriptV2Bytes = scriptV2.toByteArray(Charsets.UTF_8)
        val transientFailures = AtomicInteger(0)
        val sawRange = AtomicBoolean(false)
        val saw416 = AtomicBoolean(false)

        val (server, baseUrl) = startServer { ex ->
            when (ex.requestURI.path) {
                "/Demo/index.js" -> {
                    val range = ex.requestHeaders.getFirst("Range")
                    if (range != null && range.startsWith("bytes=")) {
                        sawRange.set(true)
                        val start = range.removePrefix("bytes=").substringBefore('-').toIntOrNull() ?: 0
                        if (start >= scriptV2Bytes.size) {
                            saw416.set(true)
                            ex.sendResponseHeaders(416, -1)
                            return@startServer
                        }
                        val slice = scriptV2Bytes.copyOfRange(start, scriptV2Bytes.size)
                        ex.responseHeaders.add("Content-Range", "bytes $start-${scriptV2Bytes.size - 1}/${scriptV2Bytes.size}")
                        ex.sendResponseHeaders(206, slice.size.toLong())
                        ex.responseBody.write(slice)
                    } else if (transientFailures.getAndIncrement() == 0) {
                        ex.sendResponseHeaders(500, -1)
                    } else {
                        ex.responseHeaders.add("ETag", "\"s-v2\"")
                        ex.sendResponseHeaders(200, scriptV2Bytes.size.toLong())
                        ex.responseBody.write(scriptV2Bytes)
                    }
                }
                else -> ex.sendResponseHeaders(404, -1)
            }
        }

        val tempDir = Files.createTempDirectory("pb-safe-upd").toFile()
        try {
            val manager = PaperbackKitManager(
                extensionsDir = tempDir,
                httpClient = OkHttpClient(),
                keepPreviousVersions = 2,
                maxDownloadBytes = 1024L,
                maxRetries = 2,
                retryDelayMillis = 10L
            )
            val srcV1 = PaperbackRepoSource(
                id = "Demo", name = "Demo", version = "1.0.0",
                apiVersion = PaperbackVersion.V0_9, repoBaseUrl = baseUrl,
                scriptUrl = "$baseUrl/Demo/index.js"
            )
            val srcV2 = srcV1.copy(version = "2.0.0", sha256 = sha256(scriptV2))

            manager.installFromScript(srcV1, scriptV1)
            manager.setStateValue("Demo", "pref", "dark")

            // Bad checksum fails & leaves v1 completely untouched
            val badUpdate = PaperbackExtensionUpdate(
                installed = manager.listInstalled().first(),
                remote = srcV2.copy(sha256 = "0000")
            )
            try {
                manager.update(badUpdate)
                fail("Expected checksum mismatch IOException")
            } catch (_: IOException) {
                // expected
            }
            assertEquals("1.0.0", manager.listInstalled().first().source.version)

            // Seed stale oversized .part file to exercise 416 recovery + retry
            val stalePart = tempDir.resolve(".download_cache/Demo/2.0.0_index.js.part")
            stalePart.parentFile.mkdirs()
            stalePart.writeBytes(ByteArray(scriptV2Bytes.size + 50))

            var progressCalls = 0
            val goodUpdate = PaperbackExtensionUpdate(
                installed = manager.listInstalled().first(),
                remote = srcV2
            )
            assertTrue(goodUpdate.isBreakingChange)

            // includeBreaking = false skips major bump
            val skipped = manager.updateMany(listOf(goodUpdate), includeBreaking = false)
            assertTrue(skipped.isEmpty())

            // Full update succeeds with progress, preserves state, and keeps v1 backup
            val results = manager.updateMany(listOf(goodUpdate), includeBreaking = true) { _, _, _ ->
                progressCalls++
            }
            assertEquals(1, results.size)
            assertTrue(results[0] is PaperbackBatchResult.Success)
            assertTrue("Expected Range header", sawRange.get())
            assertTrue("Expected 416 recovery", saw416.get())
            assertTrue("Expected progress callbacks", progressCalls > 0)
            assertEquals("2.0.0", manager.listInstalled().first().source.version)
            assertEquals("dark", manager.getStateValue("Demo", "pref"))
            assertTrue(manager.canRollback("Demo"))
            assertEquals(listOf("1.0.0"), manager.listRollbackVersions("Demo"))

            // Reversible rollback: 2.0.0 -> 1.0.0 -> 2.0.0
            val rb1 = manager.rollback("Demo")
            assertEquals("1.0.0", rb1?.source?.version)
            assertEquals("dark", manager.getStateValue("Demo", "pref"))
            val rb2 = manager.rollback("Demo")
            assertEquals("2.0.0", rb2?.source?.version)

            // Cache cleanup & uninstall backup cleanup
            manager.removeCachedItem("Demo", keepVersion = "2.0.0")
            assertTrue(manager.clearDownloadCache())
            assertTrue(manager.uninstall("Demo"))
            assertFalse(manager.canRollback("Demo"))
        } finally {
            server.stop(0)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun pathTraversalGuardRejectsEscape() {
        val tempDir = Files.createTempDirectory("pb-zipslip").toFile()
        try {
            val manager = PaperbackKitManager(tempDir)
            try {
                manager.resolveSafeChild(tempDir, "../evil.js")
                fail("Expected SecurityException for path traversal")
            } catch (_: SecurityException) {
                // expected
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
