# paperback-kit

[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](https://opensource.org/licenses/Apache-2.0)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.1%2B-purple.svg)](https://kotlinlang.org)
[![Platform](https://img.shields.io/badge/Platform-Android%20%7C%20JVM-green.svg)](https://developer.android.com)

A lightweight Kotlin/JVM library for loading and executing **Paperback 0.8 and 0.9 JavaScript extensions** (`source.js` / `index.js`) in any Android or JVM application using **QuickJS** and **OkHttp**.

## Features

- **Unified 0.8 & 0.9 Runtime (`PaperbackJsRuntime`)**: Runs both Paperback 0.8 (`Sources.*`, `App.*`, `cheerio`) and Paperback 0.9 (`source.*`, `Application.*`) JS bundles behind one clean Kotlin suspend API. Includes `Application.crypto_md5Hash`, `crypto.subtle` (`AES-CBC` `importKey` / `encrypt` / `decrypt`), numeric `DiscoverSectionType` enum support, `supertitle` mapping, and trimmed synopses.
- **Jsoup-Backed Cheerio Bridge (`JsoupCheerioBridge`)**: Provides `cheerio.load(html)` with jQuery-style selectors and DOM traversal backed by Jsoup.
- **Repository & Compilation Parser (`PaperbackRepoParser`)**: Fetches and parses `versioning.json` from any Paperback 0.8 or 0.9 repo with `ETag` / `Last-Modified` / `304` conditional caching, `forceRefresh`, `clearRepositoryCache()`, standalone `fetchRepositories(...)`, `HEAD` metadata (`fetchRemoteMetadata`) with `405`/`501` fallback, plus the compilation list from [`paperbackextensionrepo.xyz`](https://paperbackextensionrepo.xyz/).
- **Safe Extension Manager (`PaperbackKitManager`)**: Installs, caches, updates, rolls back, manages state (`state.json`), and uninstalls extensions with:
  - Semver & pre-release comparison (`PaperbackVersionComparator`), compatibility filtering (`PaperbackCompatibilityConfig`), multi-repo highest-version selection, `sha256` same-version rebuild detection (`isRebuild`), breaking-change flag (`isBreakingChange`), and `badgeCount`.
  - Atomic `.part`/`.tmp` downloads, `.download_cache` (`clearDownloadCache()`, `removeCachedItem(sourceId, keepVersion)`), HTTP `Range`/`206` resume (`If-Range`), `416` recovery, optional SHA-256 verification, transient `IOException` retries, size guards, progress callbacks, and path-traversal protection.
  - Per-item `Mutex` locks, runtime eviction before swapping files, automatic rollback on failed downloads/checksums, reversible multi-version rollback (`canRollback`, `listRollbackVersions`, `rollback`), backup cleanup on uninstall, and partial-failure-safe `updateMany` / `updateAll` (with `includeBreaking`).
- **Offline Chapter Downloader (`PaperbackChapterDownloader`)**: Downloads chapter pages with custom headers and reactive `Flow<DownloadStatus>` progress.

## Installation

### Local Maven (`publishToMavenLocal`)
```bash
./gradlew publishToMavenLocal
```
Add `mavenLocal()` to `settings.gradle.kts` and depend on:
```kotlin
dependencies {
    implementation("com.github.verizonkert:paperback-kit:0.2.0")
}
```

## Quick Usage

```kotlin
import com.paperbackkit.PaperbackKitManager
import com.paperbackkit.PaperbackRepoParser
import java.io.File

suspend fun example() {
    val manager = PaperbackKitManager(File("extensions/paperback"))

    // 1. Fetch sources from any Paperback 0.8 or 0.9 repository
    val repo = PaperbackRepoParser.fetchRepo("https://inkdex.github.io/extensions/0.9/stable")

    // 2. Install & load a source
    val installed = manager.installFromRemote(repo.sources.first())
    val runtime = manager.getOrLoadSource(installed)

    // 3. Browse discover sections, search, inspect details, chapters, and pages
    val sections = runtime.getDiscoverSections()
    val searchResults = runtime.search("Solo Leveling")
    val mangaId = searchResults.items.first().mangaId

    val details = runtime.getMangaDetails(mangaId)
    val chapters = runtime.getChapters(mangaId)
    val pages = runtime.getChapterDetails(mangaId, chapters.first().id)
}
```

## License

This project is licensed under the **Apache License 2.0**. See [LICENSE](LICENSE) for details.
