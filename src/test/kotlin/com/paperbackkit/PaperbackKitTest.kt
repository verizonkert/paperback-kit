package com.paperbackkit

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class PaperbackKitTest {

    @Test
    fun parseV08VersioningJson() {
        val json = """
            {
              "buildTime": "2026-11-30T13:17:19.727Z",
              "sources": [
                {
                  "id": "MangaDex",
                  "name": "MangaDex",
                  "author": "Nar1n & Netsky",
                  "desc": "Extension that pulls manga from MangaDex",
                  "website": "https://github.com/nar1n",
                  "contentRating": "EVERYONE",
                  "version": "3.0.6",
                  "icon": "icon.png",
                  "websiteBaseURL": "https://mangadex.org",
                  "intents": 37
                }
              ]
            }
        """.trimIndent()

        val repo = PaperbackRepoParser.parseVersioningJson(
            json,
            "https://thenetsky.github.io/community-extensions/0.8"
        )
        assertEquals(PaperbackVersion.V0_8, repo.apiVersion)
        assertEquals(1, repo.sources.size)
        val src = repo.sources.first()
        assertEquals("MangaDex", src.id)
        assertEquals(PaperbackVersion.V0_8, src.apiVersion)
        assertEquals("https://thenetsky.github.io/community-extensions/0.8/MangaDex/source.js", src.scriptUrl)
        assertEquals("https://thenetsky.github.io/community-extensions/0.8/MangaDex/includes/icon.png", src.iconUrl)
        assertEquals(ContentRating.SAFE, src.contentRating)
    }

    @Test
    fun parseV09VersioningJson() {
        val json = """
            {
              "buildTime": "2026-12-02T08:31:21.720Z",
              "builtWith": { "toolchain": "1.0.0-alpha.94", "types": "1.0.0-alpha.94" },
              "repository": { "name": "Inkdex Extensions (0.9)", "description": "Test" },
              "sources": [
                {
                  "id": "AllManga",
                  "name": "AllManga",
                  "description": "Extension that pulls content from allmanga.to.",
                  "version": "1.0.0-alpha.4",
                  "icon": "icon.png",
                  "language": "en",
                  "contentRating": "MATURE",
                  "capabilities": [1, 16, 4],
                  "developers": [{ "name": "Popmango" }]
                }
              ]
            }
        """.trimIndent()

        val repo = PaperbackRepoParser.parseVersioningJson(
            json,
            "https://inkdex.github.io/extensions/0.9/stable"
        )
        assertEquals(PaperbackVersion.V0_9, repo.apiVersion)
        assertEquals("Inkdex Extensions (0.9)", repo.name)
        val src = repo.sources.first()
        assertEquals("AllManga", src.id)
        assertEquals(PaperbackVersion.V0_9, src.apiVersion)
        assertEquals("https://inkdex.github.io/extensions/0.9/stable/AllManga/index.js", src.scriptUrl)
        assertEquals("https://inkdex.github.io/extensions/0.9/stable/AllManga/static/icon.png", src.iconUrl)
        assertEquals(ContentRating.MATURE, src.contentRating)
        assertEquals(listOf("Popmango"), src.developers)
    }

    @Test
    fun executeMockV08ExtensionWithCheerio() = runBlocking {
        val mockScript = """
            var Sources = {
                TestV08: class TestV08 {
                    constructor(cheerio) {
                        this.cheerio = cheerio;
                        this.requestManager = App.createRequestManager({ requestsPerSecond: 3 });
                    }
                    async getHomePageSections(callback) {
                        const ${'$'} = this.cheerio.load('<div class="card"><a href="/m/1" title="Solo"><img src="https://img/1.jpg"/></a></div>');
                        const items = [];
                        ${'$'}('.card a').each((i, el) => {
                            items.push(App.createPartialSourceManga({
                                mangaId: ${'$'}(el).attr('href'),
                                title: ${'$'}(el).attr('title'),
                                image: ${'$'}(el).find('img').attr('src')
                            }));
                        });
                        callback(App.createHomeSection({ id: 'popular', title: 'Popular', items: items, type: 'singleRowNormal' }));
                    }
                    async getSearchResults(query, metadata) {
                        return App.createPagedResults({
                            results: [App.createPartialSourceManga({ mangaId: 'm1', title: 'Result: ' + query.title, image: 'https://img/r.jpg' })],
                            metadata: { page: 2 }
                        });
                    }
                    async getMangaDetails(mangaId) {
                        return App.createSourceManga({
                            id: mangaId,
                            mangaInfo: App.createMangaInfo({
                                titles: ['Solo Test', 'Alt Solo'],
                                image: 'https://img/1.jpg',
                                status: 'Ongoing',
                                author: 'Author A',
                                desc: 'A great story',
                                tags: [App.createTagSection({ id: 'genres', label: 'Genres', tags: [App.createTag({ id: 'action', label: 'Action' })] })]
                            })
                        });
                    }
                    async getChapters(mangaId) {
                        return [App.createChapter({ id: 'ch1', mangaId: mangaId, chapNum: 1, name: 'Chapter 1' })];
                    }
                    async getChapterDetails(mangaId, chapterId) {
                        return App.createChapterDetails({ id: chapterId, mangaId: mangaId, pages: ['https://img/p1.jpg', 'https://img/p2.jpg'] });
                    }
                }
            };
        """.trimIndent()

        val source = PaperbackRepoSource(
            id = "TestV08",
            name = "TestV08",
            version = "1.0.0",
            apiVersion = PaperbackVersion.V0_8,
            repoBaseUrl = "https://example.com",
            scriptUrl = "https://example.com/TestV08/source.js"
        )
        val runtime = PaperbackJsRuntime(source, mockScript)

        val sections = runtime.getDiscoverSections()
        assertEquals(1, sections.size)
        assertEquals("popular", sections.first().id)

        val sectionItems = runtime.getDiscoverSectionItems("popular")
        assertEquals(1, sectionItems.items.size)
        assertEquals("Solo", sectionItems.items.first().title)

        val search = runtime.search("Dragon")
        assertTrue(search.hasNextPage)
        assertEquals("Result: Dragon", search.items.first().title)

        val details = runtime.getMangaDetails("m1")
        assertEquals("Solo Test", details.title)
        assertEquals("Author A", details.author)
        assertEquals("Action", details.tags.first().tags.first().label)

        val chapters = runtime.getChapters("m1")
        assertEquals(1, chapters.size)
        assertEquals(1.0, chapters.first().chapNum, 0.001)

        val pages = runtime.getChapterDetails("m1", "ch1")
        assertEquals(listOf("https://img/p1.jpg", "https://img/p2.jpg"), pages.pages)
    }

    @Test
    fun executeMockV09Extension() = runBlocking {
        val mockScript = """
            var source = (function(e) {
                class TestV09Extension {
                    async initialise() {
                        Application.setState('ready', 'init_flag');
                    }
                    async getDiscoverSections() {
                        return [{ id: 'latest', title: 'Latest Updates', type: 'simpleCarousel' }];
                    }
                    async getSearchResults(query, metadata) {
                        const flag = Application.getState('init_flag');
                        return {
                            items: [{ mangaId: 'm9', title: Application.decodeHTMLEntities('Test &amp; ') + query.title + ' [' + flag + ']', imageUrl: 'https://img/9.jpg' }],
                            metadata: null
                        };
                    }
                    async getMangaDetails(mangaId) {
                        return {
                            mangaId: mangaId,
                            mangaInfo: {
                                primaryTitle: 'V09 Manga',
                                secondaryTitles: ['Alt V09'],
                                thumbnailUrl: 'https://img/9.jpg',
                                synopsis: 'Synopsis 0.9',
                                author: 'Dev',
                                status: 'Completed',
                                contentRating: 'SAFE',
                                tagGroups: []
                            }
                        };
                    }
                    async getChapters(sourceManga) {
                        return [{ chapterId: 'c9', sourceManga: sourceManga, chapNum: 42, title: 'Ch 42', langCode: 'en' }];
                    }
                    async getChapterDetails(chapter) {
                        return { id: chapter.chapterId, mangaId: chapter.sourceManga.mangaId, pages: ['https://img/9_1.png'] };
                    }
                }
                e.TestV09 = new TestV09Extension();
                e.TestV09Extension = TestV09Extension;
                return e;
            })({});
        """.trimIndent()

        val source = PaperbackRepoSource(
            id = "TestV09",
            name = "TestV09",
            version = "1.0.0",
            apiVersion = PaperbackVersion.V0_9,
            repoBaseUrl = "https://example.com",
            scriptUrl = "https://example.com/TestV09/index.js"
        )
        val runtime = PaperbackJsRuntime(source, mockScript)

        val sections = runtime.getDiscoverSections()
        assertEquals("latest", sections.first().id)

        val search = runtime.search("Hero")
        assertFalse(search.hasNextPage)
        assertEquals("Test & Hero [ready]", search.items.first().title)

        val details = runtime.getMangaDetails("m9")
        assertEquals("V09 Manga", details.title)
        assertEquals(ContentRating.SAFE, details.contentRating)

        val chapters = runtime.getChapters("m9")
        assertEquals(42.0, chapters.first().chapNum, 0.001)

        val pages = runtime.getChapterDetails("m9", "c9")
        assertEquals(listOf("https://img/9_1.png"), pages.pages)
    }

    @Test
    fun managerInstallListAndUninstall() {
        val tempDir = Files.createTempDirectory("pb-kit-test").toFile()
        try {
            val manager = PaperbackKitManager(tempDir)
            val source = PaperbackRepoSource(
                id = "SampleSrc",
                name = "Sample Source",
                version = "1.0.0",
                apiVersion = PaperbackVersion.V0_9,
                repoBaseUrl = "https://example.com",
                scriptUrl = "https://example.com/SampleSrc/index.js"
            )
            val installed = manager.installFromScript(
                source,
                "var source = { SampleSrc: { async getMangaDetails(id){ return { mangaId: id, mangaInfo: { primaryTitle: 'OK' } }; } } };"
            )
            assertTrue(installed.scriptFile.exists())
            assertEquals(1, manager.listInstalled().size)

            val loaded = manager.getOrLoadSource("SampleSrc")
            assertNotNull(loaded)

            assertTrue(manager.uninstall("SampleSrc"))
            assertEquals(0, manager.listInstalled().size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun liveRepoFetchAndRealExtensions() = runBlocking {
        // 1. Fetch compilation list from paperbackextensionrepo.xyz
        val compilation = PaperbackRepoParser.fetchCompilationRepos()
        assertTrue("Expected compilation repos", compilation.isNotEmpty())

        // 2. Fetch real 0.9 repo (Inkdex) and run AllManga search
        val repo09 = PaperbackRepoParser.fetchRepo("https://inkdex.github.io/extensions/0.9/stable")
        assertEquals(PaperbackVersion.V0_9, repo09.apiVersion)
        val allManga = repo09.sources.firstOrNull { it.id == "AllManga" }
        assertNotNull("AllManga should exist in Inkdex 0.9", allManga)

        val tempDir = Files.createTempDirectory("pb-live-test").toFile()
        try {
            val manager = PaperbackKitManager(tempDir)
            val installed09 = manager.installFromRemote(allManga!!)
            val runtime09 = manager.getOrLoadSource(installed09)
            val sections09 = runtime09.getDiscoverSections()
            assertTrue("AllManga 0.9 should return discover sections", sections09.isNotEmpty())
            val search09 = runtime09.search("One Piece")
            assertTrue("AllManga 0.9 search should return items", search09.items.isNotEmpty())
            val manga09Id = search09.items.first().mangaId
            val details09 = runtime09.getMangaDetails(manga09Id)
            assertTrue("AllManga 0.9 details title should not be blank", details09.title.isNotBlank())
            val chapters09 = runtime09.getChapters(manga09Id)
            assertTrue("AllManga 0.9 should return chapters", chapters09.isNotEmpty())
            // Note: AllManga's chapter page endpoint may require Cloudflare bypass in headless JVM
            runCatching { runtime09.getChapterDetails(manga09Id, chapters09.first().id) }
                .onSuccess { assertTrue("AllManga 0.9 pages should not be empty", it.pages.isNotEmpty()) }

            // 3. Fetch real 0.8 repo (Netsky) and run MangaPlus full flow
            val repo08 = PaperbackRepoParser.fetchRepo("https://thenetsky.github.io/community-extensions/0.8")
            assertEquals(PaperbackVersion.V0_8, repo08.apiVersion)
            val mangaPlus = repo08.sources.firstOrNull { it.id == "MangaPlus" }
            assertNotNull("MangaPlus should exist in Netsky 0.8", mangaPlus)

            val installed08 = manager.installFromRemote(mangaPlus!!)
            val runtime08 = manager.getOrLoadSource(installed08)
            val sections08 = runtime08.getDiscoverSections()
            assertTrue("MangaPlus 0.8 should return discover sections", sections08.isNotEmpty())
            val items08 = runtime08.getDiscoverSectionItems(sections08.first().id)
            assertTrue("MangaPlus 0.8 section items should not be empty", items08.items.isNotEmpty())
            val manga08Id = items08.items.first().mangaId
            val details08 = runtime08.getMangaDetails(manga08Id)
            assertTrue("MangaPlus 0.8 details title should not be blank", details08.title.isNotBlank())
            val chapters08 = runtime08.getChapters(manga08Id)
            assertTrue("MangaPlus 0.8 should return chapters", chapters08.isNotEmpty())
            val pages08 = runtime08.getChapterDetails(manga08Id, chapters08.first().id)
            assertTrue("MangaPlus 0.8 should return chapter pages", pages08.pages.isNotEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun benchmarkExtensionsTimings() = runBlocking {
        val tempDir = Files.createTempDirectory("pb-bench").toFile()
        try {
            val manager = PaperbackKitManager(tempDir)
            val repo09 = PaperbackRepoParser.fetchRepo("https://inkdex.github.io/extensions/0.9/stable")
            val repo08 = PaperbackRepoParser.fetchRepo("https://thenetsky.github.io/community-extensions/0.8")

            val targets = listOfNotNull(
                repo09.sources.firstOrNull { it.id == "AllManga" },
                repo09.sources.firstOrNull { it.id == "Atsumaru" },
                repo09.sources.firstOrNull { it.id == "MangaBat" },
                repo09.sources.firstOrNull { it.id == "BunManga" },
                repo09.sources.firstOrNull { it.id == "MangaStash" },
                repo08.sources.firstOrNull { it.id == "MangaPlus" },
                repo08.sources.firstOrNull { it.id == "BatoTo" }
            )

            for (src in targets) {
                val t0 = System.currentTimeMillis()
                val installed = manager.installFromRemote(src)
                val tInstall = System.currentTimeMillis() - t0
                val rt = manager.getOrLoadSource(installed)

                val tSecStart = System.currentTimeMillis()
                var secError: String? = null
                val secs = runCatching { rt.getDiscoverSections() }
                    .onFailure { secError = it.message?.lineSequence()?.firstOrNull() }
                    .getOrElse { emptyList() }
                val tSec = System.currentTimeMillis() - tSecStart

                val tAllStart = System.currentTimeMillis()
                var okSecs = 0
                var failSecs = 0
                var totalItems = 0
                for (sec in secs) {
                    runCatching { rt.getDiscoverSectionItems(sec.id) }
                        .onSuccess { page ->
                            okSecs++
                            totalItems += page.items.size
                        }
                        .onFailure { failSecs++ }
                }
                val tAll = System.currentTimeMillis() - tAllStart

                println(
                    "BENCH [${src.id} ${src.apiVersion}] install=${tInstall}ms, " +
                        "discoverSections=${tSec}ms (${secs.size} secs${secError?.let { ", err=$it" } ?: ""}), " +
                        "allSections=${tAll}ms (ok=$okSecs, fail=$failSecs, items=$totalItems)"
                )
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun auditAllRepoExtensions() = runBlocking {
        val fastClient = okhttp3.OkHttpClient.Builder()
            .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        val tempDir = Files.createTempDirectory("pb-audit").toFile()
        try {
            val manager = PaperbackKitManager(tempDir, fastClient)
            val repos = listOf(
                PaperbackRepoParser.fetchRepo("https://inkdex.github.io/extensions/0.9/stable", fastClient),
                PaperbackRepoParser.fetchRepo("https://thenetsky.github.io/community-extensions/0.8", fastClient)
            )
            for (repo in repos) {
                println("AUDIT_REPO: ${repo.name} (${repo.apiVersion}) - ${repo.sources.size} sources")
                for (src in repo.sources) {
                    val t0 = System.currentTimeMillis()
                    val status = runCatching {
                        val inst = manager.installFromRemote(src)
                        val rt = manager.getOrLoadSource(inst)
                        val secs = rt.getDiscoverSections()
                        val firstItems = if (secs.isNotEmpty()) {
                            rt.getDiscoverSectionItems(secs.first().id).items.size
                        } else {
                            rt.search("One").items.size
                        }
                        rt.close()
                        "OK (secs=${secs.size}, firstItems=$firstItems, ${System.currentTimeMillis() - t0}ms)"
                    }.getOrElse { err ->
                        val msg = err.message ?: err::class.simpleName
                        "FAIL ($msg, ${System.currentTimeMillis() - t0}ms)"
                    }
                    println("AUDIT [${repo.apiVersion}] ${src.id}: $status")
                }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun debugRuntimeGaps() = runBlocking {
        val tempDir = Files.createTempDirectory("pb-gaps").toFile()
        try {
            val manager = PaperbackKitManager(tempDir)
            val repoPirate = runCatching { PaperbackRepoParser.fetchRepo("https://read.pirate.vodka/") }.getOrNull()
            val ms = repoPirate?.sources?.firstOrNull { it.id == "MangaStash" }
            if (ms != null) {
                val res = runCatching {
                    val inst = manager.installFromRemote(ms)
                    val rt = manager.getOrLoadSource(inst)
                    val search = rt.search("Solo Leveling")
                    val firstId = search.items.first().mangaId
                    val d = rt.getMangaDetails(firstId)
                    val ch = rt.getChapters(firstId)
                    "OK (id=$firstId, title=${d.title}, author=${d.author}, chapters=${ch.size})"
                }.getOrElse { "ERR: ${it.message}" }
                println("GAP [MangaStash detail]: $res")
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun auditAll09Repos() = runBlocking {
        val fastClient = okhttp3.OkHttpClient.Builder()
            .connectTimeout(7, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        val tempDir = Files.createTempDirectory("pb-audit-09").toFile()
        try {
            val manager = PaperbackKitManager(tempDir, fastClient)
            val allRepos = PaperbackRepoParser.fetchCompilationRepos(httpClient = fastClient)
                .filter { it.version == "0.9" }
            println("AUDIT09_TOTAL_REPOS: ${allRepos.size}")

            var totalSources = 0
            var totalOk = 0
            var totalZero = 0
            var totalFail = 0

            for (comp in allRepos) {
                val url = comp.manifestUrl.ifBlank { comp.installUrl }
                val repo = runCatching { PaperbackRepoParser.fetchRepo(url, fastClient) }.getOrNull()
                if (repo == null) {
                    println("AUDIT09_REPO_FAIL: ${comp.name} ($url)")
                    continue
                }
                println("AUDIT09_REPO: ${comp.name} ($url) -> ${repo.sources.size} sources")
                for (src in repo.sources) {
                    totalSources++
                    val t0 = System.currentTimeMillis()
                    val status = runCatching {
                        val inst = manager.installFromRemote(src)
                        val rt = manager.getOrLoadSource(inst)
                        val secs = rt.getDiscoverSections()
                        val firstItems = if (secs.isNotEmpty()) {
                            rt.getDiscoverSectionItems(secs.first().id).items.size
                        } else {
                            rt.search("One").items.size
                        }
                        rt.close()
                        if (firstItems > 0) totalOk++ else totalZero++
                        "OK (secs=${secs.size}, items=$firstItems, ${System.currentTimeMillis() - t0}ms)"
                    }.getOrElse { err ->
                        totalFail++
                        val msg = err.message?.lineSequence()?.firstOrNull() ?: err::class.simpleName
                        "FAIL ($msg, ${System.currentTimeMillis() - t0}ms)"
                    }
                    println("AUDIT09 [${comp.name}] ${src.id}: $status")
                }
            }
            println("AUDIT09_SUMMARY: repos=${allRepos.size}, sources=$totalSources, okWithItems=$totalOk, okZeroItems=$totalZero, fail=$totalFail")
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun auditAll08Repos() = runBlocking {
        val fastClient = okhttp3.OkHttpClient.Builder()
            .connectTimeout(7, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        val tempDir = Files.createTempDirectory("pb-audit-08").toFile()
        try {
            val manager = PaperbackKitManager(tempDir, fastClient)
            val allRepos = PaperbackRepoParser.fetchCompilationRepos(httpClient = fastClient)
                .filter { it.version == "0.8" }
            println("AUDIT08_TOTAL_REPOS: ${allRepos.size}")

            var totalSources = 0
            var totalOk = 0
            var totalZero = 0
            var totalFail = 0

            for (comp in allRepos) {
                val url = comp.manifestUrl.ifBlank { comp.installUrl }
                val repo = runCatching { PaperbackRepoParser.fetchRepo(url, fastClient) }.getOrNull()
                if (repo == null) {
                    println("AUDIT08_REPO_FAIL: ${comp.name} ($url)")
                    continue
                }
                println("AUDIT08_REPO: ${comp.name} ($url) -> ${repo.sources.size} sources")
                for (src in repo.sources) {
                    totalSources++
                    val t0 = System.currentTimeMillis()
                    val status = runCatching {
                        val inst = manager.installFromRemote(src)
                        val rt = manager.getOrLoadSource(inst)
                        val secs = rt.getDiscoverSections()
                        val firstItems = if (secs.isNotEmpty()) {
                            rt.getDiscoverSectionItems(secs.first().id).items.size
                        } else {
                            rt.search("One").items.size
                        }
                        rt.close()
                        if (firstItems > 0) totalOk++ else totalZero++
                        "OK (secs=${secs.size}, items=$firstItems, ${System.currentTimeMillis() - t0}ms)"
                    }.getOrElse { err ->
                        totalFail++
                        val msg = err.message?.lineSequence()?.firstOrNull() ?: err::class.simpleName
                        "FAIL ($msg, ${System.currentTimeMillis() - t0}ms)"
                    }
                    println("AUDIT08 [${comp.name}] ${src.id}: $status")
                }
            }
            println("AUDIT08_SUMMARY: repos=${allRepos.size}, sources=$totalSources, okWithItems=$totalOk, okZeroItems=$totalZero, fail=$totalFail")
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun checkFiltersSupport() = runBlocking {
        val fastClient = okhttp3.OkHttpClient.Builder()
            .connectTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        val tempDir = Files.createTempDirectory("pb-filters").toFile()
        try {
            val manager = PaperbackKitManager(tempDir, fastClient)
            val repos = listOfNotNull(
                runCatching { PaperbackRepoParser.fetchRepo("https://inkdex.github.io/extensions/0.9/stable", fastClient) }.getOrNull(),
                runCatching { PaperbackRepoParser.fetchRepo("https://poppingmangosources.github.io/general-extensions-mangago/0.9/test/", fastClient) }.getOrNull(),
                runCatching { PaperbackRepoParser.fetchRepo("https://thenetsky.github.io/community-extensions/0.8", fastClient) }.getOrNull()
            )
            for (repo in repos) {
                for (src in repo.sources) {
                    val info = runCatching {
                        val inst = manager.installFromRemote(src)
                        val rt = manager.getOrLoadSource(inst)
                        val filters = rt.getSearchFilters().filter { it.options.isNotEmpty() }
                        rt.close()
                        if (filters.isNotEmpty()) {
                            "HAS_FILTERS (${filters.size} groups: ${filters.joinToString { "${it.title}(${it.options.size})" }})"
                        } else {
                            "NO_FILTERS"
                        }
                    }.getOrElse { "ERR: ${it.message?.lineSequence()?.firstOrNull()}" }
                    if (info.startsWith("HAS_FILTERS")) {
                        println("FILTER [${repo.name} ${repo.apiVersion}] ${src.id}: $info")
                    }
                }
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun persistentStateHeadersAndWebViewHandler() = runBlocking {
        val tempDir = Files.createTempDirectory("pb-persist-test").toFile()
        try {
            val script = """
                var source = (function(e) {
                    Application.registerInterceptor('hdr', {
                        interceptRequest: async (req) => {
                            req.headers = Object.assign({}, req.headers, { Referer: 'https://cdn.example.com/' });
                            return req;
                        },
                        interceptResponse: async (_req, _res, buf) => buf
                    });
                    e.PersistSrc = {
                        async initialise() {
                            Application.setState('v1', 'my_key');
                        },
                        async getMangaDetails(id) {
                            const wv = await Application.executeInWebView({ url: 'https://example.com/' + id });
                            return {
                                mangaId: id,
                                mangaInfo: {
                                    primaryTitle: String(Application.getState('my_key')) + ':' + String(wv && wv.token)
                                }
                            };
                        }
                    };
                    return e;
                })({});
            """.trimIndent()

            val src = PaperbackRepoSource(
                id = "PersistSrc",
                name = "PersistSrc",
                version = "1.0.0",
                apiVersion = PaperbackVersion.V0_9,
                repoBaseUrl = "https://example.com",
                scriptUrl = "https://example.com/PersistSrc/index.js"
            )

            // 1. Install, run initialise + WebView + getHeadersForUrl, then close
            val mgr1 = PaperbackKitManager(
                tempDir,
                webViewHandler = PaperbackWebViewHandler { """{"token":"wv_ok"}""" }
            )
            val inst1 = mgr1.installFromScript(src, script)
            val rt1 = mgr1.getOrLoadSource(inst1)

            val details = rt1.getMangaDetails("m1")
            assertEquals("v1:wv_ok", details.title)

            val headers = rt1.getHeadersForUrl("https://cdn.example.com/page1.jpg")
            assertEquals("https://cdn.example.com/", headers["Referer"])
            rt1.close()

            // 2. Recreate manager on same directory and verify state.json survived
            val mgr2 = PaperbackKitManager(tempDir)
            assertEquals("\"v1\"", mgr2.getStateValue("PersistSrc", "my_key"))
            mgr2.setStateValue("PersistSrc", "custom_cfg", "dark")
            assertEquals("dark", mgr2.getStateValue("PersistSrc", "custom_cfg"))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
