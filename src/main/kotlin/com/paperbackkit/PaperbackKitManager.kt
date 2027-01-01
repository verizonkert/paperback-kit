package com.paperbackkit

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * High-level manager for installing, caching, loading, safely updating, rolling back,
 * and uninstalling Paperback 0.8 and 0.9 extensions in a local directory.
 */
class PaperbackKitManager(
    private val extensionsDir: File,
    private val httpClient: OkHttpClient = PaperbackJsRuntime.defaultHttpClient,
    private val webViewHandler: PaperbackWebViewHandler? = null,
    private val keepPreviousVersions: Int = DEFAULT_KEEP_PREVIOUS_VERSIONS,
    private val maxDownloadBytes: Long = DEFAULT_MAX_DOWNLOAD_BYTES,
    private val maxRetries: Int = DEFAULT_MAX_RETRIES,
    private val retryDelayMillis: Long = DEFAULT_RETRY_DELAY_MILLIS
) {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    private val runtimeCache = ConcurrentHashMap<String, PaperbackJsRuntime>()
    private val stateStores = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()
    private val itemLocks = ConcurrentHashMap<String, Mutex>()

    private val downloadCacheDir: File
        get() = File(extensionsDir, DOWNLOAD_CACHE_DIR_NAME)

    init {
        if (!extensionsDir.exists()) {
            extensionsDir.mkdirs()
        }
    }

    /**
     * Downloads and installs a Paperback source bundle (`source.js` or `index.js`) from its remote repo.
     * Supports atomic temp-file downloads, HTTP `Range`/`206` resume, `416` recovery, retries,
     * bounded size guard, optional SHA-256 verification, and preserves the previous version for rollback.
     *
     * If download, checksum verification, or validation fails, any previously installed version is left untouched.
     */
    suspend fun installFromRemote(
        source: PaperbackRepoSource,
        expectedSha256: String? = source.sha256,
        onProgress: ((bytesRead: Long, totalBytes: Long) -> Unit)? = null
    ): PaperbackInstalledExtension = withItemLock(source.id) {
        withContext(Dispatchers.IO) {
            val cachedBundle = cacheFileFor(source.id, source.version, source.apiVersion)
            cachedBundle.parentFile?.mkdirs()

            downloadFileAtomically(
                url = source.scriptUrl,
                destination = cachedBundle,
                expectedSha256 = expectedSha256,
                onProgress = onProgress
            )

            val scriptContent = cachedBundle.readText(Charsets.UTF_8)
            if (scriptContent.isBlank()) {
                cachedBundle.delete()
                throw IOException("Downloaded extension bundle is empty for ${source.id}")
            }

            installFromScriptUnlocked(source, scriptContent)
        }
    }

    /**
     * Installs a Paperback source from an already-fetched JS bundle string.
     * Evicts any active runtime before swapping files and backs up the previous version for rollback.
     */
    fun installFromScript(
        source: PaperbackRepoSource,
        scriptContent: String
    ): PaperbackInstalledExtension = runBlocking {
        withItemLock(source.id) {
            installFromScriptUnlocked(source, scriptContent)
        }
    }

    private fun installFromScriptUnlocked(
        source: PaperbackRepoSource,
        scriptContent: String
    ): PaperbackInstalledExtension {
        if (scriptContent.isBlank()) {
            throw IllegalArgumentException("Extension script cannot be blank for ${source.id}")
        }

        val extDir = extensionDir(source.id)
        if (!extDir.exists()) extDir.mkdirs()

        // Evict active runtime BEFORE swapping files on disk
        runtimeCache.remove(source.id)?.close()

        // Back up previous installed version (for manual rollback) if present
        backupCurrentVersionIfPresent(extDir)

        val scriptFileName = scriptFileNameFor(source.apiVersion)
        val scriptFile = File(extDir, scriptFileName)
        val metaFile = File(extDir, META_FILE_NAME)

        val scriptTmp = File(extDir, "$scriptFileName.tmp")
        val metaTmp = File(extDir, "$META_FILE_NAME.tmp")
        try {
            scriptTmp.writeText(scriptContent, Charsets.UTF_8)
            metaTmp.writeText(json.encodeToString(source), Charsets.UTF_8)

            moveReplace(scriptTmp, scriptFile)
            moveReplace(metaTmp, metaFile)
        } catch (t: Throwable) {
            scriptTmp.delete()
            metaTmp.delete()
            throw t
        }

        return PaperbackInstalledExtension(
            source = source,
            scriptFile = scriptFile,
            installedAtMillis = scriptFile.lastModified()
        )
    }

    /**
     * Lists all locally installed Paperback extensions.
     */
    fun listInstalled(): List<PaperbackInstalledExtension> {
        val dirs = extensionsDir.listFiles { file ->
            file.isDirectory && file.name != DOWNLOAD_CACHE_DIR_NAME
        } ?: return emptyList()
        return dirs.mapNotNull { dir ->
            readInstalledFromDir(dir)
        }.sortedBy { it.source.name.lowercase() }
    }

    /**
     * Returns a cached or newly-created [PaperbackJsRuntime] for an installed extension.
     */
    fun getOrLoadSource(installed: PaperbackInstalledExtension): PaperbackJsRuntime {
        return runtimeCache.computeIfAbsent(installed.source.id) {
            val script = installed.scriptFile.readText(Charsets.UTF_8)
            val store = loadOrCreateStateStore(installed.source.id)
            PaperbackJsRuntime(
                sourceInfo = installed.source,
                scriptContent = script,
                httpClient = httpClient,
                stateStore = store,
                webViewHandler = webViewHandler,
                onStateChanged = { saveStateStore(installed.source.id, store) }
            )
        }
    }

    /**
     * Looks up an installed extension by [sourceId] and returns its [PaperbackJsRuntime].
     */
    fun getOrLoadSource(sourceId: String): PaperbackJsRuntime? {
        runtimeCache[sourceId]?.let { return it }
        val installed = listInstalled().firstOrNull { it.source.id == sourceId } ?: return null
        return getOrLoadSource(installed)
    }

    /**
     * Reads a persisted state value for [sourceId].
     */
    fun getStateValue(sourceId: String, key: String): String? {
        return loadOrCreateStateStore(sourceId)[key]
    }

    /**
     * Sets (or removes when `null`) a persisted state value for [sourceId].
     */
    fun setStateValue(sourceId: String, key: String, value: String?) {
        val store = loadOrCreateStateStore(sourceId)
        if (value == null) {
            store.remove(key)
        } else {
            store[key] = value
        }
        saveStateStore(sourceId, store)
    }

    /**
     * Clears all persisted state for [sourceId].
     */
    fun clearState(sourceId: String) {
        stateStores[sourceId]?.clear()
        val stateFile = File(extensionDir(sourceId), STATE_FILE_NAME)
        if (stateFile.exists()) stateFile.delete()
    }

    /**
     * Clears the entire local bundle download cache.
     */
    fun clearDownloadCache(): Boolean {
        return if (downloadCacheDir.exists()) downloadCacheDir.deleteRecursively() else true
    }

    /**
     * Removes cached download bundles for [sourceId], optionally keeping [keepVersion].
     */
    fun removeCachedItem(sourceId: String, keepVersion: String? = null) {
        val itemCacheDir = resolveSafeChild(downloadCacheDir, sanitizeId(sourceId))
        if (!itemCacheDir.exists()) return
        if (keepVersion == null) {
            itemCacheDir.deleteRecursively()
            return
        }
        val safeKeep = sanitizeId(keepVersion)
        itemCacheDir.listFiles()?.forEach { child ->
            if (!child.name.startsWith("${safeKeep}_")) {
                child.deleteRecursively()
            }
        }
    }

    /**
     * Returns whether a previous backup version exists on disk for [sourceId].
     */
    fun hasPreviousVersion(sourceId: String): Boolean = listRollbackVersions(sourceId).isNotEmpty()

    /**
     * Alias for [hasPreviousVersion].
     */
    fun canRollback(sourceId: String): Boolean = hasPreviousVersion(sourceId)

    /**
     * Lists available backup version strings for [sourceId], newest first.
     */
    fun listRollbackVersions(sourceId: String): List<String> {
        val backupsDir = File(extensionDir(sourceId), BACKUPS_DIR_NAME)
        val dirs = backupsDir.listFiles { f -> f.isDirectory } ?: return emptyList()
        return dirs.mapNotNull { dir ->
            val metaFile = File(dir, META_FILE_NAME)
            if (!metaFile.exists()) return@mapNotNull null
            val src = runCatching {
                json.decodeFromString<PaperbackRepoSource>(metaFile.readText(Charsets.UTF_8))
            }.getOrNull() ?: return@mapNotNull null
            dir.lastModified() to src.version
        }.sortedByDescending { it.first }.map { it.second }
    }

    /**
     * Rolls back [sourceId] to its previous working version (or a specific [targetVersion]).
     * Swaps the currently installed version into backups first, so calling [rollback] again
     * can swap forward (reversible rollback). Preserves `state.json`.
     */
    suspend fun rollback(
        sourceId: String,
        targetVersion: String? = null
    ): PaperbackInstalledExtension? = withItemLock(sourceId) {
        withContext(Dispatchers.IO) {
            val extDir = extensionDir(sourceId)
            val backupsDir = File(extDir, BACKUPS_DIR_NAME)
            val backupDirs = backupsDir.listFiles { f -> f.isDirectory }
                ?.sortedByDescending { it.lastModified() }
                .orEmpty()
            if (backupDirs.isEmpty()) return@withContext null

            val chosenDir = if (targetVersion != null) {
                backupDirs.firstOrNull { dir ->
                    val meta = File(dir, META_FILE_NAME)
                    meta.exists() && runCatching {
                        json.decodeFromString<PaperbackRepoSource>(meta.readText(Charsets.UTF_8)).version == targetVersion
                    }.getOrDefault(false)
                }
            } else {
                backupDirs.firstOrNull()
            } ?: return@withContext null

            val targetInstalled = readInstalledFromDir(chosenDir) ?: return@withContext null
            val targetScriptText = targetInstalled.scriptFile.readText(Charsets.UTF_8)

            // Evict active runtime before swapping
            runtimeCache.remove(sourceId)?.close()

            // Remove chosen backup into temp memory before backing up current so reversible swap works cleanly
            val previousCurrent = readInstalledFromDir(extDir)
            chosenDir.deleteRecursively()

            if (previousCurrent != null) {
                saveBackup(extDir, previousCurrent)
            }

            val scriptFile = File(extDir, scriptFileNameFor(targetInstalled.source.apiVersion))
            val metaFile = File(extDir, META_FILE_NAME)
            val scriptTmp = File(extDir, "${scriptFile.name}.tmp")
            val metaTmp = File(extDir, "$META_FILE_NAME.tmp")
            scriptTmp.writeText(targetScriptText, Charsets.UTF_8)
            metaTmp.writeText(json.encodeToString(targetInstalled.source), Charsets.UTF_8)
            moveReplace(scriptTmp, scriptFile)
            moveReplace(metaTmp, metaFile)

            PaperbackInstalledExtension(
                source = targetInstalled.source,
                scriptFile = scriptFile,
                installedAtMillis = scriptFile.lastModified()
            )
        }
    }

    /**
     * Queries pre-download HTTP `HEAD` metadata (size, `Last-Modified`, `ETag`) for [source].
     * Gracefully returns `null` when a server does not support `HEAD` (`405` / `501`).
     */
    suspend fun fetchRemoteMetadata(source: PaperbackRepoSource): PaperbackRemoteMetadata? {
        return PaperbackRepoParser.fetchRemoteMetadata(source.scriptUrl, httpClient)
    }

    /**
     * Checks locally installed extensions against their source repositories (or an explicit list
     * of [repoUrls]), selecting the **highest compatible version** per extension ID across repos.
     * Also detects same-version rebuilds when `remote.sha256` differs from the local script's SHA-256.
     */
    suspend fun checkForUpdates(
        repoUrls: List<String> = emptyList(),
        forceRefresh: Boolean = false,
        compatibility: PaperbackCompatibilityConfig? = null
    ): List<PaperbackExtensionUpdate> = checkForUpdates(
        installed = listInstalled(),
        repoUrls = repoUrls,
        forceRefresh = forceRefresh,
        compatibility = compatibility
    )

    /**
     * Overload accepting a caller-provided [installed] list instead of scanning disk.
     */
    suspend fun checkForUpdates(
        installed: List<PaperbackInstalledExtension>,
        repoUrls: List<String> = emptyList(),
        forceRefresh: Boolean = false,
        compatibility: PaperbackCompatibilityConfig? = null
    ): List<PaperbackExtensionUpdate> = withContext(Dispatchers.IO) {
        if (installed.isEmpty()) return@withContext emptyList()

        val targetUrls = if (repoUrls.isNotEmpty()) {
            repoUrls.map { it.trim().trimEnd('/') }.filter { it.isNotBlank() }.distinct()
        } else {
            installed.map { it.source.repoBaseUrl.trim().trimEnd('/') }
                .filter { it.isNotBlank() }
                .distinct()
        }

        val bestCandidateById = LinkedHashMap<String, PaperbackRepoSource>()
        val repoResults = PaperbackRepoParser.fetchRepositories(targetUrls, httpClient, forceRefresh)
        for (res in repoResults) {
            val repo = (res as? PaperbackBatchResult.Success)?.value ?: continue
            for (src in repo.sources) {
                if (compatibility != null && !compatibility.isCompatible(src)) continue
                val existing = bestCandidateById[src.id]
                if (existing == null || PaperbackVersionComparator.isNewer(src.version, existing.version)) {
                    bestCandidateById[src.id] = src
                }
            }
        }

        installed.mapNotNull { ext ->
            val remote = bestCandidateById[ext.source.id] ?: return@mapNotNull null
            val cmp = PaperbackVersionComparator.compare(remote.version, ext.source.version)
            val isRebuild = if (cmp == 0 && !remote.sha256.isNullOrBlank() && ext.scriptFile.exists()) {
                val localHash = sha256Hex(ext.scriptFile)
                !localHash.equals(remote.sha256, ignoreCase = true)
            } else {
                false
            }
            if (cmp > 0 || isRebuild) {
                PaperbackExtensionUpdate(
                    installed = ext,
                    remote = remote,
                    repoUrl = remote.repoBaseUrl,
                    oldVersion = ext.source.version,
                    newVersion = remote.version,
                    isRebuild = isRebuild,
                    isBreakingChange = PaperbackVersionComparator.isMajorBump(ext.source.version, remote.version),
                    remoteSha256 = remote.sha256
                )
            } else {
                null
            }
        }
    }

    /**
     * Downloads and installs a single [update] with optional byte progress callback,
     * preserving persisted state and backing up the previous version for rollback.
     */
    suspend fun update(
        update: PaperbackExtensionUpdate,
        onProgress: ((bytesRead: Long, totalBytes: Long) -> Unit)? = null
    ): PaperbackInstalledExtension {
        return installFromRemote(
            source = update.remote,
            expectedSha256 = update.remoteSha256,
            onProgress = onProgress
        )
    }

    /**
     * Alias for [update] kept for backwards compatibility.
     */
    suspend fun updateExtension(update: PaperbackExtensionUpdate): PaperbackInstalledExtension {
        return update(update, null)
    }

    /**
     * Updates a caller-provided list of [updates], returning partial-failure-safe results per ID.
     * Set [includeBreaking] to `false` to skip major-version breaking updates.
     */
    suspend fun updateMany(
        updates: List<PaperbackExtensionUpdate>,
        includeBreaking: Boolean = true,
        onProgress: ((sourceId: String, bytesRead: Long, totalBytes: Long) -> Unit)? = null
    ): List<PaperbackBatchResult<PaperbackInstalledExtension>> = withContext(Dispatchers.IO) {
        val eligible = if (includeBreaking) updates else updates.filterNot { it.isBreakingChange }
        eligible.map { upd ->
            try {
                val inst = update(upd) { read, total ->
                    onProgress?.invoke(upd.remote.id, read, total)
                }
                PaperbackBatchResult.Success(upd.remote.id, inst)
            } catch (t: Throwable) {
                PaperbackBatchResult.Failure(upd.remote.id, t)
            }
        }
    }

    /**
     * Checks for updates across [repoUrls] and installs all eligible updates with partial-failure-safe results.
     */
    suspend fun updateAll(
        repoUrls: List<String> = emptyList(),
        includeBreaking: Boolean = true,
        forceRefresh: Boolean = false,
        compatibility: PaperbackCompatibilityConfig? = null,
        onProgress: ((sourceId: String, bytesRead: Long, totalBytes: Long) -> Unit)? = null
    ): List<PaperbackBatchResult<PaperbackInstalledExtension>> {
        val updates = checkForUpdates(
            repoUrls = repoUrls,
            forceRefresh = forceRefresh,
            compatibility = compatibility
        )
        return updateMany(updates, includeBreaking = includeBreaking, onProgress = onProgress)
    }

    /**
     * Uninstalls a locally cached extension by [sourceId], including rollback backups and download cache.
     */
    fun uninstall(sourceId: String): Boolean = runBlocking {
        withItemLock(sourceId) {
            runtimeCache.remove(sourceId)?.close()
            stateStores.remove(sourceId)
            removeCachedItem(sourceId)
            val dir = extensionDir(sourceId)
            if (dir.exists()) dir.deleteRecursively() else false
        }
    }

    /**
     * Safely resolves [entryName] beneath [baseDir], throwing [SecurityException] on path traversal (`../`).
     */
    internal fun resolveSafeChild(baseDir: File, entryName: String): File {
        val canonicalBase = baseDir.canonicalFile
        val resolved = File(canonicalBase, entryName).canonicalFile
        if (!resolved.path.startsWith(canonicalBase.path + File.separator) && resolved != canonicalBase) {
            throw SecurityException("Path traversal detected: $entryName")
        }
        return resolved
    }

    private suspend fun downloadFileAtomically(
        url: String,
        destination: File,
        expectedSha256: String? = null,
        onProgress: ((bytesRead: Long, totalBytes: Long) -> Unit)? = null
    ) {
        val partFile = File(destination.parentFile, "${destination.name}.part")
        val partMetaFile = File(destination.parentFile, "${destination.name}.part.meta")

        var attempt = 0
        var lastError: Throwable? = null
        while (attempt <= maxRetries) {
            try {
                var existingBytes = if (partFile.exists()) partFile.length() else 0L
                val savedValidator = if (partMetaFile.exists()) {
                    partMetaFile.readText(Charsets.UTF_8).trim().takeIf { it.isNotBlank() }
                } else {
                    null
                }

                val reqBuilder = Request.Builder()
                    .url(url)
                    .header("User-Agent", PaperbackJsRuntime.DEFAULT_USER_AGENT)
                    .get()

                if (existingBytes > 0L) {
                    reqBuilder.header("Range", "bytes=$existingBytes-")
                    if (savedValidator != null) {
                        reqBuilder.header("If-Range", savedValidator)
                    }
                }

                var shouldRestartFromZero = false
                httpClient.newCall(reqBuilder.build()).execute().use { response ->
                    if (response.code == 416) {
                        // Stale/invalid partial file: clean up and retry cleanly from 0
                        partFile.delete()
                        partMetaFile.delete()
                        shouldRestartFromZero = true
                        return@use
                    }
                    if (!response.isSuccessful) {
                        throw IOException("HTTP ${response.code} downloading $url")
                    }

                    val body = response.body ?: throw IOException("Empty response body from $url")
                    val append = response.code == 206 && existingBytes > 0L
                    if (!append) {
                        existingBytes = 0L
                    }

                    val validator = response.header("ETag") ?: response.header("Last-Modified")
                    if (!validator.isNullOrBlank()) {
                        partMetaFile.writeText(validator, Charsets.UTF_8)
                    }

                    val contentLength = body.contentLength()
                    val totalBytes = if (contentLength >= 0L) existingBytes + contentLength else -1L
                    if (totalBytes > maxDownloadBytes) {
                        throw IOException("Download exceeds maximum allowed size ($totalBytes > $maxDownloadBytes bytes)")
                    }

                    var bytesReadTotal = existingBytes
                    FileOutputStream(partFile, append).use { out ->
                        body.byteStream().use { input ->
                            val buf = ByteArray(8 * 1024)
                            while (true) {
                                val read = input.read(buf)
                                if (read == -1) break
                                bytesReadTotal += read
                                if (bytesReadTotal > maxDownloadBytes) {
                                    partFile.delete()
                                    partMetaFile.delete()
                                    throw IOException("Download exceeded maximum allowed size ($maxDownloadBytes bytes)")
                                }
                                out.write(buf, 0, read)
                                onProgress?.invoke(bytesReadTotal, totalBytes)
                            }
                        }
                    }
                }

                if (shouldRestartFromZero) {
                    // Immediate clean retry from byte 0
                    attempt++
                    continue
                }

                if (!expectedSha256.isNullOrBlank()) {
                    val actual = sha256Hex(partFile)
                    if (!actual.equals(expectedSha256.trim(), ignoreCase = true)) {
                        partFile.delete()
                        partMetaFile.delete()
                        throw IOException("SHA-256 checksum mismatch for $url (expected $expectedSha256, got $actual)")
                    }
                }

                moveReplace(partFile, destination)
                partMetaFile.delete()
                return
            } catch (io: IOException) {
                lastError = io
                if (io.message?.contains("checksum mismatch", ignoreCase = true) == true ||
                    io.message?.contains("maximum allowed size", ignoreCase = true) == true
                ) {
                    throw io
                }
                attempt++
                if (attempt <= maxRetries && retryDelayMillis > 0L) {
                    delay(retryDelayMillis)
                }
            }
        }
        throw lastError ?: IOException("Failed to download $url")
    }

    private fun backupCurrentVersionIfPresent(extDir: File) {
        if (keepPreviousVersions <= 0) return
        val current = readInstalledFromDir(extDir) ?: return
        saveBackup(extDir, current)
    }

    private fun saveBackup(extDir: File, installed: PaperbackInstalledExtension) {
        val backupsDir = File(extDir, BACKUPS_DIR_NAME)
        if (!backupsDir.exists()) backupsDir.mkdirs()

        val stamp = System.currentTimeMillis()
        val safeVer = sanitizeId(installed.source.version)
        val backupDir = resolveSafeChild(backupsDir, "${safeVer}_$stamp")
        backupDir.mkdirs()

        val scriptCopy = File(backupDir, installed.scriptFile.name)
        installed.scriptFile.copyTo(scriptCopy, overwrite = true)
        File(backupDir, META_FILE_NAME).writeText(json.encodeToString(installed.source), Charsets.UTF_8)

        // Trim older backups beyond keepPreviousVersions
        val sorted = backupsDir.listFiles { f -> f.isDirectory }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        sorted.drop(keepPreviousVersions).forEach { it.deleteRecursively() }
    }

    private fun readInstalledFromDir(dir: File): PaperbackInstalledExtension? {
        val metaFile = File(dir, META_FILE_NAME)
        if (!metaFile.exists()) return null
        val source = runCatching {
            json.decodeFromString<PaperbackRepoSource>(metaFile.readText(Charsets.UTF_8))
        }.getOrNull() ?: return null

        val scriptFile = File(dir, scriptFileNameFor(source.apiVersion))
            .takeIf { it.exists() }
            ?: File(dir, "source.js").takeIf { it.exists() }
            ?: File(dir, "index.js").takeIf { it.exists() }
            ?: return null

        return PaperbackInstalledExtension(
            source = source,
            scriptFile = scriptFile,
            installedAtMillis = scriptFile.lastModified()
        )
    }

    private fun cacheFileFor(sourceId: String, version: String, apiVersion: PaperbackVersion): File {
        val dir = resolveSafeChild(downloadCacheDir, sanitizeId(sourceId))
        val safeVer = sanitizeId(version)
        val fileName = "${safeVer}_${scriptFileNameFor(apiVersion)}"
        return resolveSafeChild(dir, fileName)
    }

    private fun moveReplace(src: File, dst: File) {
        if (dst.exists()) {
            dst.delete()
        }
        if (!src.renameTo(dst)) {
            src.copyTo(dst, overwrite = true)
            src.delete()
        }
    }

    private fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                md.update(buf, 0, read)
            }
        }
        val digest = md.digest()
        return buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xff
                append("0123456789abcdef"[v ushr 4])
                append("0123456789abcdef"[v and 0x0f])
            }
        }
    }

    private suspend fun <T> withItemLock(sourceId: String, block: suspend () -> T): T {
        val lock = itemLocks.computeIfAbsent(sourceId) { Mutex() }
        return lock.withLock { block() }
    }

    private fun loadOrCreateStateStore(sourceId: String): ConcurrentHashMap<String, String> {
        return stateStores.computeIfAbsent(sourceId) {
            val map = ConcurrentHashMap<String, String>()
            val stateFile = File(extensionDir(sourceId), STATE_FILE_NAME)
            if (stateFile.exists()) {
                runCatching {
                    val decoded = json.decodeFromString<Map<String, String>>(stateFile.readText(Charsets.UTF_8))
                    map.putAll(decoded)
                }
            }
            map
        }
    }

    private fun saveStateStore(sourceId: String, store: Map<String, String>) {
        val dir = extensionDir(sourceId)
        if (!dir.exists()) dir.mkdirs()
        val stateFile = File(dir, STATE_FILE_NAME)
        runCatching {
            stateFile.writeText(json.encodeToString(store.toMap()), Charsets.UTF_8)
        }
    }

    private fun extensionDir(sourceId: String): File {
        return resolveSafeChild(extensionsDir, sanitizeId(sourceId))
    }

    private fun scriptFileNameFor(apiVersion: PaperbackVersion): String {
        return if (apiVersion == PaperbackVersion.V0_9) "index.js" else "source.js"
    }

    private fun sanitizeId(raw: String): String {
        return raw.replace(Regex("[^a-zA-Z0-9._-]"), "_")
    }

    companion object {
        private const val META_FILE_NAME = "metadata.json"
        private const val STATE_FILE_NAME = "state.json"
        private const val BACKUPS_DIR_NAME = "backups"
        private const val DOWNLOAD_CACHE_DIR_NAME = ".download_cache"
        const val DEFAULT_KEEP_PREVIOUS_VERSIONS = 3
        const val DEFAULT_MAX_DOWNLOAD_BYTES = 20L * 1024 * 1024
        const val DEFAULT_MAX_RETRIES = 2
        const val DEFAULT_RETRY_DELAY_MILLIS = 500L
    }
}
