package com.paperbackkit

import kotlinx.serialization.Serializable
import java.io.File

/**
 * Supported Paperback extension API generations.
 */
enum class PaperbackVersion {
    V0_8,
    V0_9
}

/**
 * Content rating declared by a Paperback source or manga.
 */
enum class ContentRating {
    SAFE,
    MATURE,
    ADULT,
    UNKNOWN;

    companion object {
        fun fromString(raw: String?): ContentRating = when (raw?.trim()?.uppercase()) {
            "SAFE", "EVERYONE" -> SAFE
            "MATURE" -> MATURE
            "ADULT", "18+" -> ADULT
            else -> UNKNOWN
        }
    }
}

/**
 * Metadata for a single source entry parsed from a Paperback repository `versioning.json`.
 */
@Serializable
data class PaperbackRepoSource(
    val id: String,
    val name: String,
    val version: String,
    val description: String = "",
    val iconUrl: String = "",
    val websiteUrl: String = "",
    val language: String = "en",
    val contentRating: ContentRating = ContentRating.UNKNOWN,
    val apiVersion: PaperbackVersion,
    val repoBaseUrl: String,
    val scriptUrl: String,
    val capabilities: List<Int> = emptyList(),
    val intents: Int = 0,
    val developers: List<String> = emptyList(),
    val sha256: String? = null,
    val minAppVersion: String? = null,
    val maxAppVersion: String? = null
)

/**
 * Parsed Paperback extension repository (`versioning.json`).
 */
@Serializable
data class PaperbackRepoInfo(
    val name: String,
    val description: String = "",
    val baseUrl: String,
    val apiVersion: PaperbackVersion,
    val sources: List<PaperbackRepoSource>
)

/**
 * Entry from the Paperback Extension Repo Compilation List (`paperbackextensionrepo.xyz/repos.json`).
 */
@Serializable
data class PaperbackCompilationRepo(
    val name: String,
    val version: String,
    val category: String = "",
    val installUrl: String = "",
    val manifestUrl: String = "",
    val githubUrl: String = ""
)

/**
 * Full manga/comic details returned by a Paperback source.
 */
@Serializable
data class PaperbackManga(
    val id: String,
    val title: String,
    val imageUrl: String = "",
    val subtitle: String? = null,
    val synopsis: String? = null,
    val author: String? = null,
    val artist: String? = null,
    val status: String? = null,
    val rating: Double? = null,
    val contentRating: ContentRating = ContentRating.UNKNOWN,
    val tags: List<PaperbackTagGroup> = emptyList(),
    val shareUrl: String? = null,
    val additionalTitles: List<String> = emptyList()
)

@Serializable
data class PaperbackTag(
    val id: String,
    val label: String
)

@Serializable
data class PaperbackTagGroup(
    val id: String,
    val label: String,
    val tags: List<PaperbackTag> = emptyList()
)

/**
 * Lightweight manga item returned by search or discover/home sections.
 */
@Serializable
data class PaperbackSearchItem(
    val mangaId: String,
    val title: String,
    val imageUrl: String = "",
    val subtitle: String? = null,
    val contentRating: ContentRating = ContentRating.UNKNOWN,
    val metadataJson: String? = null
)

/**
 * Paginated search or discover section result.
 */
@Serializable
data class PaperbackSearchPage(
    val items: List<PaperbackSearchItem> = emptyList(),
    val hasNextPage: Boolean = false,
    val metadataJson: String? = null
)

/**
 * Discover / Home section descriptor.
 */
@Serializable
data class PaperbackDiscoverSection(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val type: String = "simpleCarousel"
)

/**
 * Chapter metadata for a manga.
 */
@Serializable
data class PaperbackChapter(
    val id: String,
    val mangaId: String,
    val chapNum: Double = 0.0,
    val volume: Double? = null,
    val title: String? = null,
    val langCode: String? = null,
    val publishDate: String? = null,
    val group: String? = null,
    val sortingIndex: Int = 0
)

/**
 * Resolved chapter pages (image URLs) and optional HTTP headers required to fetch them.
 */
@Serializable
data class PaperbackChapterDetails(
    val id: String,
    val mangaId: String,
    val pages: List<String> = emptyList(),
    val headers: Map<String, String> = emptyMap()
)

/**
 * Search filter definition exposed by an extension.
 */
@Serializable
data class PaperbackSearchFilter(
    val id: String,
    val title: String,
    val type: String = "dropdown",
    val options: List<PaperbackFilterOption> = emptyList(),
    val valueJson: String? = null
)

@Serializable
data class PaperbackFilterOption(
    val id: String,
    val value: String
)

/**
 * Represents a locally cached/installed Paperback extension bundle.
 */
data class PaperbackInstalledExtension(
    val source: PaperbackRepoSource,
    val scriptFile: File,
    val installedAtMillis: Long = System.currentTimeMillis()
)

/**
 * Represents an available update for an installed Paperback extension.
 */
data class PaperbackExtensionUpdate(
    val installed: PaperbackInstalledExtension,
    val remote: PaperbackRepoSource,
    val repoUrl: String = remote.repoBaseUrl,
    val oldVersion: String = installed.source.version,
    val newVersion: String = remote.version,
    val isRebuild: Boolean = false,
    val isBreakingChange: Boolean = PaperbackVersionComparator.isMajorBump(installed.source.version, remote.version),
    val remoteSha256: String? = remote.sha256
)

/**
 * Convenience badge count for a list of pending extension updates.
 */
val List<PaperbackExtensionUpdate>.badgeCount: Int
    get() = size

/**
 * HTTP `HEAD` (or fallback) metadata for a remote extension bundle.
 */
data class PaperbackRemoteMetadata(
    val contentLength: Long? = null,
    val lastModified: String? = null,
    val etag: String? = null
)

/**
 * Partial-failure-safe result for a single item in a batch fetch or update operation.
 */
sealed class PaperbackBatchResult<out T> {
    abstract val id: String

    data class Success<out T>(
        override val id: String,
        val value: T
    ) : PaperbackBatchResult<T>()

    data class Failure(
        override val id: String,
        val error: Throwable
    ) : PaperbackBatchResult<Nothing>()
}

/**
 * Compatibility filter applied when checking or selecting extension updates.
 */
data class PaperbackCompatibilityConfig(
    val supportedApiVersions: Set<PaperbackVersion> = setOf(PaperbackVersion.V0_8, PaperbackVersion.V0_9),
    val appVersion: String? = null
) {
    fun isCompatible(source: PaperbackRepoSource): Boolean {
        if (source.apiVersion !in supportedApiVersions) return false
        val current = appVersion?.takeIf { it.isNotBlank() } ?: return true
        val min = source.minAppVersion?.takeIf { it.isNotBlank() }
        val max = source.maxAppVersion?.takeIf { it.isNotBlank() }
        if (min != null && PaperbackVersionComparator.compare(current, min) < 0) return false
        if (max != null && PaperbackVersionComparator.compare(current, max) > 0) return false
        return true
    }
}

/**
 * Semver-aware version comparator supporting core versions (`1.2.3`) and pre-release labels
 * (`1.0.0-alpha.4`, `1.0.0-rc.1`).
 */
object PaperbackVersionComparator {
    private data class ParsedVersion(
        val core: List<Int>,
        val preRelease: List<String>
    )

    private fun parse(raw: String): ParsedVersion {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V").substringBefore('+')
        val dashIdx = cleaned.indexOf('-')
        val corePart = if (dashIdx >= 0) cleaned.substring(0, dashIdx) else cleaned
        val prePart = if (dashIdx >= 0) cleaned.substring(dashIdx + 1) else ""
        val core = corePart.split('.').mapNotNull { it.toIntOrNull() }.ifEmpty { listOf(0) }
        val pre = if (prePart.isBlank()) emptyList() else prePart.split('.').filter { it.isNotBlank() }
        return ParsedVersion(core, pre)
    }

    fun compare(a: String, b: String): Int {
        val va = parse(a)
        val vb = parse(b)
        val maxCore = maxOf(va.core.size, vb.core.size)
        for (i in 0 until maxCore) {
            val ai = va.core.getOrElse(i) { 0 }
            val bi = vb.core.getOrElse(i) { 0 }
            if (ai != bi) return ai.compareTo(bi)
        }
        if (va.preRelease.isEmpty() && vb.preRelease.isEmpty()) return 0
        if (va.preRelease.isEmpty()) return 1 // release > pre-release
        if (vb.preRelease.isEmpty()) return -1
        val maxPre = maxOf(va.preRelease.size, vb.preRelease.size)
        for (i in 0 until maxPre) {
            val ap = va.preRelease.getOrNull(i) ?: return -1
            val bp = vb.preRelease.getOrNull(i) ?: return 1
            val an = ap.toIntOrNull()
            val bn = bp.toIntOrNull()
            val cmp = when {
                an != null && bn != null -> an.compareTo(bn)
                an != null -> -1
                bn != null -> 1
                else -> ap.compareTo(bp, ignoreCase = true)
            }
            if (cmp != 0) return cmp
        }
        return 0
    }

    fun isNewer(candidate: String, current: String): Boolean = compare(candidate, current) > 0

    fun isMajorBump(oldVersion: String, newVersion: String): Boolean {
        val oldMajor = parse(oldVersion).core.firstOrNull() ?: 0
        val newMajor = parse(newVersion).core.firstOrNull() ?: 0
        return newMajor > oldMajor
    }
}

/**
 * Optional host-provided handler for Paperback 0.9 `Application.executeInWebView` requests
 * (for example, solving Cloudflare or login challenges in an Android WebView).
 */
fun interface PaperbackWebViewHandler {
    suspend fun execute(requestJson: String): String?
}

/**
 * Reactive status emitted by [PaperbackChapterDownloader].
 */
sealed class DownloadStatus {
    data object Starting : DownloadStatus()
    data class Downloading(
        val completedPages: Int,
        val totalPages: Int,
        val progress: Float
    ) : DownloadStatus()
    data class Completed(
        val outputDir: File,
        val files: List<File>
    ) : DownloadStatus()
    data class Error(val cause: Throwable) : DownloadStatus()
}
