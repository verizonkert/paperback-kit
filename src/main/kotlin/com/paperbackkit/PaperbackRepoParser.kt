package com.paperbackkit

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Fetches and parses Paperback 0.8 and 0.9 extension repository manifests (`versioning.json`)
 * as well as the compilation list at `https://paperbackextensionrepo.xyz/repos.json`.
 *
 * Supports HTTP conditional caching (`ETag` / `Last-Modified` / `304 Not Modified`),
 * force refresh (`CacheControl.FORCE_NETWORK`), multi-repo fetching, and pre-download
 * HTTP `HEAD` metadata lookups with graceful `405` / `501` fallback.
 */
object PaperbackRepoParser {

    const val COMPILATION_REPOS_URL = "https://paperbackextensionrepo.xyz/repos.json"
    private const val DEFAULT_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"

    private data class CachedManifest(
        val body: String,
        val etag: String? = null,
        val lastModified: String? = null
    )

    private val manifestCache = ConcurrentHashMap<String, CachedManifest>()

    val defaultHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /**
     * Clears the in-memory HTTP conditional cache for repository manifests.
     */
    fun clearRepositoryCache() {
        manifestCache.clear()
    }

    /**
     * Fetches and parses a Paperback repository's `versioning.json`.
     * Accepts either a base repo URL (e.g. `https://inkdex.github.io/extensions/0.9/stable`)
     * or a direct URL to `versioning.json`.
     *
     * When [forceRefresh] is `false`, sends `If-None-Match` / `If-Modified-Since` headers if
     * cached and returns the cached manifest on HTTP `304 Not Modified`.
     * When [forceRefresh] is `true`, bypasses conditional caching using `CacheControl.FORCE_NETWORK`.
     */
    suspend fun fetchRepo(
        repoUrl: String,
        httpClient: OkHttpClient = defaultHttpClient,
        forceRefresh: Boolean = false
    ): PaperbackRepoInfo = withContext(Dispatchers.IO) {
        val manifestUrl = resolveManifestUrl(repoUrl)
        val baseUrl = manifestUrl.substringBeforeLast('/')

        val body = executeGetConditional(manifestUrl, httpClient, forceRefresh)
        parseVersioningJson(body, baseUrl)
    }

    /**
     * Fetches multiple Paperback repositories independently, returning a partial-failure-safe
     * list of [PaperbackBatchResult] entries (one per URL).
     */
    suspend fun fetchRepositories(
        repoUrls: List<String>,
        httpClient: OkHttpClient = defaultHttpClient,
        forceRefresh: Boolean = false
    ): List<PaperbackBatchResult<PaperbackRepoInfo>> = withContext(Dispatchers.IO) {
        repoUrls
            .map { it.trim().trimEnd('/') }
            .filter { it.isNotBlank() }
            .distinct()
            .map { url ->
                try {
                    PaperbackBatchResult.Success(url, fetchRepo(url, httpClient, forceRefresh))
                } catch (t: Throwable) {
                    PaperbackBatchResult.Failure(url, t)
                }
            }
    }

    /**
     * Queries pre-download metadata (`Content-Length`, `Last-Modified`, `ETag`) via HTTP `HEAD`.
     * Gracefully falls back (returns `null` without throwing) when a server responds `405` or `501`
     * or does not support `HEAD`.
     */
    suspend fun fetchRemoteMetadata(
        url: String,
        httpClient: OkHttpClient = defaultHttpClient
    ): PaperbackRemoteMetadata? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", DEFAULT_USER_AGENT)
            .head()
            .build()

        runCatching {
            httpClient.newCall(request).execute().use { response ->
                when (response.code) {
                    405, 501 -> return@withContext null
                    in 200..299 -> {
                        val contentLength = response.header("Content-Length")?.toLongOrNull()
                        val lastModified = response.header("Last-Modified")
                        val etag = response.header("ETag")
                        return@withContext PaperbackRemoteMetadata(
                            contentLength = contentLength,
                            lastModified = lastModified,
                            etag = etag
                        )
                    }
                    else -> return@withContext null
                }
            }
        }.getOrNull()
    }

    /**
     * Parses raw `versioning.json` text into [PaperbackRepoInfo].
     * Automatically detects Paperback 0.8 vs 0.9 format.
     */
    fun parseVersioningJson(jsonText: String, baseUrl: String): PaperbackRepoInfo {
        val cleanBase = baseUrl.trimEnd('/')
        val root = JSONObject(jsonText)
        val builtWithTypes = root.optJSONObject("builtWith")?.optString("types").orEmpty()
        val isV09Header = builtWithTypes.startsWith("1.") || builtWithTypes.startsWith("0.9")

        val repoObj = root.optJSONObject("repository")
        val repoName = repoObj?.optString("name")?.takeIf { it.isNotBlank() }
            ?: cleanBase.substringAfter("://").substringBefore("/")
        val repoDesc = repoObj?.optString("description").orEmpty()

        val sourcesArr = root.optJSONArray("sources") ?: JSONArray()
        val sources = buildList {
            for (i in 0 until sourcesArr.length()) {
                val obj = sourcesArr.optJSONObject(i) ?: continue
                val id = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
                val name = obj.optString("name").ifBlank { id }
                val version = obj.optString("version").ifBlank { "0.0.0" }
                val icon = obj.optString("icon").ifBlank { "icon.png" }

                val sourceIsV09 = obj.has("capabilities") || obj.has("developers") ||
                    (isV09Header && !obj.has("intents"))
                val apiVersion = if (sourceIsV09) PaperbackVersion.V0_9 else PaperbackVersion.V0_8

                val scriptUrl = if (sourceIsV09) {
                    "$cleanBase/$id/index.js"
                } else {
                    "$cleanBase/$id/source.js"
                }

                val iconUrl = if (icon.startsWith("http://") || icon.startsWith("https://")) {
                    icon
                } else if (sourceIsV09) {
                    "$cleanBase/$id/static/$icon"
                } else {
                    "$cleanBase/$id/includes/$icon"
                }

                val capabilities = buildList {
                    val capArr = obj.optJSONArray("capabilities")
                    if (capArr != null) {
                        for (c in 0 until capArr.length()) {
                            add(capArr.optInt(c))
                        }
                    }
                }

                val developers = buildList {
                    val devArr = obj.optJSONArray("developers")
                    if (devArr != null) {
                        for (d in 0 until devArr.length()) {
                            val devName = devArr.optJSONObject(d)?.optString("name")
                            if (!devName.isNullOrBlank()) add(devName)
                        }
                    }
                    val author = obj.optString("author")
                    if (isEmpty() && author.isNotBlank()) add(author)
                }

                val description = obj.optString("description")
                    .ifBlank { obj.optString("desc") }
                val website = obj.optString("websiteBaseURL")
                    .ifBlank { obj.optString("website") }
                val sha256 = obj.optString("sha256").takeIf { it.isNotBlank() }
                val minAppVersion = obj.optString("minAppVersion").takeIf { it.isNotBlank() }
                val maxAppVersion = obj.optString("maxAppVersion").takeIf { it.isNotBlank() }

                add(
                    PaperbackRepoSource(
                        id = id,
                        name = name,
                        version = version,
                        description = description,
                        iconUrl = iconUrl,
                        websiteUrl = website,
                        language = obj.optString("language").ifBlank { "en" },
                        contentRating = ContentRating.fromString(obj.optString("contentRating")),
                        apiVersion = apiVersion,
                        repoBaseUrl = cleanBase,
                        scriptUrl = scriptUrl,
                        capabilities = capabilities,
                        intents = obj.optInt("intents", 0),
                        developers = developers,
                        sha256 = sha256,
                        minAppVersion = minAppVersion,
                        maxAppVersion = maxAppVersion
                    )
                )
            }
        }

        val apiVersion = if (sources.any { it.apiVersion == PaperbackVersion.V0_9 } ||
            (sources.isEmpty() && isV09Header)
        ) {
            PaperbackVersion.V0_9
        } else {
            PaperbackVersion.V0_8
        }

        return PaperbackRepoInfo(
            name = repoName,
            description = repoDesc,
            baseUrl = cleanBase,
            apiVersion = apiVersion,
            sources = sources
        )
    }

    /**
     * Fetches the curated repository compilation list from `paperbackextensionrepo.xyz/repos.json`.
     */
    suspend fun fetchCompilationRepos(
        url: String = COMPILATION_REPOS_URL,
        httpClient: OkHttpClient = defaultHttpClient
    ): List<PaperbackCompilationRepo> = withContext(Dispatchers.IO) {
        val body = executeGet(url, httpClient)
        val root = JSONObject(body)
        val reposArr = root.optJSONArray("repos") ?: JSONArray()
        buildList {
            for (i in 0 until reposArr.length()) {
                val obj = reposArr.optJSONObject(i) ?: continue
                val manifest = obj.optString("manifest").ifBlank { obj.optString("install") }
                add(
                    PaperbackCompilationRepo(
                        name = obj.optString("name"),
                        version = obj.optString("version"),
                        category = obj.optString("category"),
                        installUrl = obj.optString("install"),
                        manifestUrl = manifest,
                        githubUrl = obj.optString("github")
                    )
                )
            }
        }
    }

    private fun resolveManifestUrl(repoUrl: String): String {
        val trimmed = repoUrl.trim().trimEnd('/')
        return if (trimmed.endsWith(".json", ignoreCase = true)) {
            trimmed
        } else {
            "$trimmed/versioning.json"
        }
    }

    private fun executeGetConditional(
        url: String,
        httpClient: OkHttpClient,
        forceRefresh: Boolean
    ): String {
        val cached = if (forceRefresh) null else manifestCache[url]
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", DEFAULT_USER_AGENT)
            .get()

        if (forceRefresh) {
            reqBuilder.cacheControl(CacheControl.FORCE_NETWORK)
        } else if (cached != null) {
            cached.etag?.let { reqBuilder.header("If-None-Match", it) }
            cached.lastModified?.let { reqBuilder.header("If-Modified-Since", it) }
        }

        httpClient.newCall(reqBuilder.build()).execute().use { response ->
            if (response.code == 304 && cached != null) {
                return cached.body
            }
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code} fetching $url")
            }
            val body = response.body?.string() ?: throw IOException("Empty response from $url")
            manifestCache[url] = CachedManifest(
                body = body,
                etag = response.header("ETag") ?: cached?.etag,
                lastModified = response.header("Last-Modified") ?: cached?.lastModified
            )
            return body
        }
    }

    internal fun executeGet(url: String, httpClient: OkHttpClient): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", DEFAULT_USER_AGENT)
            .get()
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code} fetching $url")
            }
            return response.body?.string() ?: throw IOException("Empty response from $url")
        }
    }
}
