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
    val developers: List<String> = emptyList()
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
    val remote: PaperbackRepoSource
)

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
