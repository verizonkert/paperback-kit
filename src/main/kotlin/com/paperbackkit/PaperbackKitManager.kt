package com.paperbackkit

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * High-level manager for installing, caching, loading, and uninstalling
 * Paperback 0.8 and 0.9 extensions in a local directory.
 */
class PaperbackKitManager(
    private val extensionsDir: File,
    private val httpClient: OkHttpClient = PaperbackJsRuntime.defaultHttpClient,
    private val webViewHandler: PaperbackWebViewHandler? = null
) {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    private val runtimeCache = ConcurrentHashMap<String, PaperbackJsRuntime>()
    private val stateStores = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()

    init {
        if (!extensionsDir.exists()) {
            extensionsDir.mkdirs()
        }
    }

    /**
     * Downloads and installs a Paperback source bundle (`source.js` or `index.js`) from its remote repo.
     */
    suspend fun installFromRemote(source: PaperbackRepoSource): PaperbackInstalledExtension =
        withContext(Dispatchers.IO) {
            val scriptContent = PaperbackRepoParser.executeGet(source.scriptUrl, httpClient)
            installFromScript(source, scriptContent)
        }

    /**
     * Installs a Paperback source from an already-fetched JS bundle string.
     */
    fun installFromScript(
        source: PaperbackRepoSource,
        scriptContent: String
    ): PaperbackInstalledExtension {
        val extDir = extensionDir(source.id)
        if (!extDir.exists()) extDir.mkdirs()

        val scriptFileName = if (source.apiVersion == PaperbackVersion.V0_9) "index.js" else "source.js"
        val scriptFile = File(extDir, scriptFileName)
        scriptFile.writeText(scriptContent, Charsets.UTF_8)

        val metaFile = File(extDir, META_FILE_NAME)
        metaFile.writeText(json.encodeToString(source), Charsets.UTF_8)

        runtimeCache.remove(source.id)?.close()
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
        val dirs = extensionsDir.listFiles { file -> file.isDirectory } ?: return emptyList()
        return dirs.mapNotNull { dir ->
            val metaFile = File(dir, META_FILE_NAME)
            if (!metaFile.exists()) return@mapNotNull null
            val source = runCatching {
                json.decodeFromString<PaperbackRepoSource>(metaFile.readText(Charsets.UTF_8))
            }.getOrNull() ?: return@mapNotNull null

            val scriptFile = File(dir, if (source.apiVersion == PaperbackVersion.V0_9) "index.js" else "source.js")
                .takeIf { it.exists() }
                ?: File(dir, "source.js").takeIf { it.exists() }
                ?: File(dir, "index.js").takeIf { it.exists() }
                ?: return@mapNotNull null

            PaperbackInstalledExtension(
                source = source,
                scriptFile = scriptFile,
                installedAtMillis = scriptFile.lastModified()
            )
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
     * Checks installed extensions against their source repositories (or an explicit list of [repoUrls])
     * and returns those with a different/newer remote version.
     */
    suspend fun checkForUpdates(
        repoUrls: List<String> = emptyList()
    ): List<PaperbackExtensionUpdate> = withContext(Dispatchers.IO) {
        val installed = listInstalled()
        if (installed.isEmpty()) return@withContext emptyList()

        val targetUrls = if (repoUrls.isNotEmpty()) {
            repoUrls.map { it.trim().trimEnd('/') }.distinct()
        } else {
            installed.map { it.source.repoBaseUrl.trim().trimEnd('/') }.filter { it.isNotBlank() }.distinct()
        }

        val remoteSourcesByKey = LinkedHashMap<String, PaperbackRepoSource>()
        for (url in targetUrls) {
            val repo = runCatching { PaperbackRepoParser.fetchRepo(url, httpClient) }.getOrNull() ?: continue
            for (src in repo.sources) {
                remoteSourcesByKey["${src.repoBaseUrl.trimEnd('/')}/${src.id}"] = src
                remoteSourcesByKey.putIfAbsent(src.id, src)
            }
        }

        installed.mapNotNull { ext ->
            val key = "${ext.source.repoBaseUrl.trimEnd('/')}/${ext.source.id}"
            val remote = remoteSourcesByKey[key] ?: remoteSourcesByKey[ext.source.id] ?: return@mapNotNull null
            if (remote.version != ext.source.version) {
                PaperbackExtensionUpdate(installed = ext, remote = remote)
            } else {
                null
            }
        }
    }

    /**
     * Downloads and installs an update returned by [checkForUpdates], preserving persisted state.
     */
    suspend fun updateExtension(update: PaperbackExtensionUpdate): PaperbackInstalledExtension {
        return installFromRemote(update.remote)
    }

    /**
     * Uninstalls a locally cached extension by [sourceId].
     */
    fun uninstall(sourceId: String): Boolean {
        runtimeCache.remove(sourceId)?.close()
        stateStores.remove(sourceId)
        val dir = extensionDir(sourceId)
        return if (dir.exists()) dir.deleteRecursively() else false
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
        val safeId = sourceId.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(extensionsDir, safeId)
    }

    companion object {
        private const val META_FILE_NAME = "metadata.json"
        private const val STATE_FILE_NAME = "state.json"
    }
}
