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
    private val httpClient: OkHttpClient = PaperbackJsRuntime.defaultHttpClient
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
            val store = stateStores.computeIfAbsent(installed.source.id) { ConcurrentHashMap() }
            PaperbackJsRuntime(
                sourceInfo = installed.source,
                scriptContent = script,
                httpClient = httpClient,
                stateStore = store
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
     * Uninstalls a locally cached extension by [sourceId].
     */
    fun uninstall(sourceId: String): Boolean {
        runtimeCache.remove(sourceId)?.close()
        stateStores.remove(sourceId)
        val dir = extensionDir(sourceId)
        return if (dir.exists()) dir.deleteRecursively() else false
    }

    private fun extensionDir(sourceId: String): File {
        val safeId = sourceId.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(extensionsDir, safeId)
    }

    companion object {
        private const val META_FILE_NAME = "metadata.json"
    }
}
