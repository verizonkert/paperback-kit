package com.paperbackkit

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.util.concurrent.Executors
import okhttp3.Headers.Companion.toHeaders
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.parser.Parser
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Sandboxed QuickJS runtime that executes Paperback 0.8 (`source.js`) and 0.9 (`index.js`)
 * JavaScript extensions and exposes a unified Kotlin suspend API.
 */
class PaperbackJsRuntime(
    val sourceInfo: PaperbackRepoSource,
    private val scriptContent: String,
    private val httpClient: OkHttpClient = defaultHttpClient,
    private val stateStore: MutableMap<String, String> = ConcurrentHashMap(),
    private val webViewHandler: PaperbackWebViewHandler? = null,
    private val onStateChanged: (() -> Unit)? = null
) : Closeable {

    private val vmDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pb-qjs-${sourceInfo.id}").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val vmMutex = Mutex()
    private var qjsInstance: QuickJs? = null
    private var isBootstrapped = false

    override fun close() {
        runCatching { qjsInstance?.close() }
        qjsInstance = null
        isBootstrapped = false
        vmDispatcher.close()
    }

    /**
     * Fetches discover / home page sections exposed by the extension.
     */
    suspend fun getDiscoverSections(): List<PaperbackDiscoverSection> {
        val raw = runExtensionCall(
            """
            (async () => {
                if (__pb_isV09) {
                    if (typeof __pb_ext.getDiscoverSections === 'function') {
                        const secs = await __pb_ext.getDiscoverSections();
                        return JSON.stringify((secs || []).map(s => ({
                            id: String(s.id || ''),
                            title: String(s.title || ''),
                            subtitle: s.subtitle != null ? String(s.subtitle) : null,
                            type: (s.type !== undefined && s.type !== null) ? String(s.type) : 'simpleCarousel'
                        })));
                    }
                    return '[]';
                } else {
                    if (typeof __pb_ext.getHomePageSections === 'function') {
                        const collected = [];
                        await __pb_ext.getHomePageSections((section) => {
                            if (section) collected.push(section);
                        });
                        return JSON.stringify(collected.map(s => ({
                            id: String(s.id || ''),
                            title: String(s.title || ''),
                            subtitle: null,
                            type: String(s.type || 'singleRowNormal')
                        })));
                    }
                    return '[]';
                }
            })()
            """.trimIndent()
        )
        return parseDiscoverSections(raw)
    }

    /**
     * Fetches items for a discover / home section (with optional pagination metadata JSON).
     */
    suspend fun getDiscoverSectionItems(
        sectionId: String,
        metadataJson: String? = null
    ): PaperbackSearchPage {
        val secJson = JSONObject.quote(sectionId)
        val metaExpr = metadataJson?.takeIf { it.isNotBlank() } ?: "undefined"
        val raw = runExtensionCall(
            """
            (async () => {
                if (__pb_isV09) {
                    if (typeof __pb_ext.getDiscoverSectionItems === 'function') {
                        const secs = typeof __pb_ext.getDiscoverSections === 'function'
                            ? await __pb_ext.getDiscoverSections()
                            : [];
                        const target = (secs || []).find(s => s && s.id === $secJson) || { id: $secJson, title: $secJson, type: 'simpleCarousel' };
                        const res = await __pb_ext.getDiscoverSectionItems(target, $metaExpr);
                        return JSON.stringify(__pb_normalizePagedResults(res));
                    }
                    return JSON.stringify({ items: [], hasNextPage: false, metadataJson: null });
                } else {
                    const metaArg = $metaExpr;
                    if (metaArg === undefined && typeof __pb_ext.getHomePageSections === 'function') {
                        let found = null;
                        await __pb_ext.getHomePageSections((section) => {
                            if (section && section.id === $secJson) found = section;
                        });
                        if (found && Array.isArray(found.items) && found.items.length > 0) {
                            return JSON.stringify(__pb_normalizePagedResults({
                                results: found.items,
                                metadata: found.containsMoreItems ? { page: 1 } : null
                            }));
                        }
                    }
                    if (typeof __pb_ext.getViewMoreItems === 'function') {
                        const res = await __pb_ext.getViewMoreItems($secJson, metaArg);
                        return JSON.stringify(__pb_normalizePagedResults(res));
                    }
                    return JSON.stringify({ items: [], hasNextPage: false, metadataJson: null });
                }
            })()
            """.trimIndent()
        )
        return parseSearchPage(raw)
    }

    /**
     * Fetches search filters / tags defined by the extension.
     */
    suspend fun getSearchFilters(): List<PaperbackSearchFilter> {
        val raw = runExtensionCall(
            """
            (async () => {
                if (__pb_isV09) {
                    if (typeof __pb_ext.getSearchFilters === 'function') {
                        const filters = await __pb_ext.getSearchFilters();
                        return JSON.stringify(__pb_normalizeFilters(filters || []));
                    }
                    return '[]';
                } else {
                    if (typeof __pb_ext.getSearchTags === 'function') {
                        const tags = await __pb_ext.getSearchTags();
                        return JSON.stringify(__pb_normalizeFilters(tags || []));
                    }
                    return '[]';
                }
            })()
            """.trimIndent()
        )
        return parseSearchFilters(raw)
    }

    /**
     * Searches the source by keyword query, optional pagination metadata, and optional tags/filters.
     */
    suspend fun search(
        query: String,
        metadataJson: String? = null,
        includedTags: List<String> = emptyList(),
        excludedTags: List<String> = emptyList(),
        filtersJson: String? = null
    ): PaperbackSearchPage {
        val qJson = JSONObject.quote(query)
        val metaExpr = metadataJson?.takeIf { it.isNotBlank() } ?: "undefined"
        val incJson = JSONArray(includedTags).toString()
        val excJson = JSONArray(excludedTags).toString()
        val fExpr = filtersJson?.takeIf { it.isNotBlank() } ?: "[]"
        val raw = runExtensionCall(
            """
            (async () => {
                const searchQuery = {
                    title: $qJson,
                    includedTags: $incJson.map(id => ({ id: id, label: id })),
                    excludedTags: $excJson.map(id => ({ id: id, label: id })),
                    filters: $fExpr,
                    parameters: {}
                };
                if (typeof __pb_ext.getSearchResults === 'function') {
                    const res = await __pb_ext.getSearchResults(searchQuery, $metaExpr);
                    return JSON.stringify(__pb_normalizePagedResults(res));
                }
                return JSON.stringify({ items: [], hasNextPage: false, metadataJson: null });
            })()
            """.trimIndent()
        )
        return parseSearchPage(raw)
    }

    /**
     * Fetches full manga details for [mangaId].
     */
    suspend fun getMangaDetails(mangaId: String): PaperbackManga {
        val idJson = JSONObject.quote(mangaId)
        val raw = runExtensionCall(
            """
            (async () => {
                const res = await __pb_ext.getMangaDetails($idJson);
                return JSON.stringify(__pb_normalizeManga(res, $idJson));
            })()
            """.trimIndent()
        )
        return parseManga(raw, mangaId)
    }

    /**
     * Fetches the chapter list for [mangaId].
     */
    suspend fun getChapters(mangaId: String): List<PaperbackChapter> {
        val idJson = JSONObject.quote(mangaId)
        val raw = runExtensionCall(
            """
            (async () => {
                let res;
                if (__pb_isV09) {
                    const sourceManga = {
                        mangaId: $idJson,
                        mangaInfo: {
                            primaryTitle: '',
                            secondaryTitles: [],
                            thumbnailUrl: '',
                            synopsis: '',
                            contentRating: 'EVERYONE',
                            tagGroups: []
                        }
                    };
                    res = await __pb_ext.getChapters(sourceManga);
                } else {
                    res = await __pb_ext.getChapters($idJson);
                }
                return JSON.stringify((res || []).map((c, idx) => __pb_normalizeChapter(c, $idJson, idx)));
            })()
            """.trimIndent()
        )
        return parseChapters(raw, mangaId)
    }

    /**
     * Resolves page image URLs (and optional headers) for a chapter.
     */
    suspend fun getChapterDetails(mangaId: String, chapterId: String): PaperbackChapterDetails {
        val mJson = JSONObject.quote(mangaId)
        val cJson = JSONObject.quote(chapterId)
        val raw = runExtensionCall(
            """
            (async () => {
                let res;
                if (__pb_isV09) {
                    const chapterObj = {
                        chapterId: $cJson,
                        sourceManga: {
                            mangaId: $mJson,
                            mangaInfo: { primaryTitle: '', secondaryTitles: [], thumbnailUrl: '', synopsis: '', contentRating: 'EVERYONE', tagGroups: [] }
                        },
                        chapNum: 0,
                        langCode: 'en',
                        sortingIndex: 0
                    };
                    res = await __pb_ext.getChapterDetails(chapterObj);
                } else {
                    res = await __pb_ext.getChapterDetails($mJson, $cJson);
                }
                const pages = Array.isArray(res && res.pages) ? res.pages.map(String) : [];
                let headers = Object.assign({}, (res && res.headers) || {});
                if (pages.length > 0 && Object.keys(headers).length === 0) {
                    try {
                        let imgReq = { url: pages[0], method: 'GET', headers: {} };
                        if (__pb_isV09) {
                            for (const entry of __pb_interceptors) {
                                if (entry.interceptor && typeof entry.interceptor.interceptRequest === 'function') {
                                    imgReq = await entry.interceptor.interceptRequest(imgReq);
                                }
                            }
                        } else if (__pb_ext && __pb_ext.requestManager && typeof __pb_ext.requestManager.__interceptRequest === 'function') {
                            imgReq = await __pb_ext.requestManager.__interceptRequest(imgReq);
                        }
                        if (imgReq && imgReq.headers) {
                            headers = Object.assign(headers, imgReq.headers);
                        }
                    } catch (_) {}
                }
                return JSON.stringify({
                    id: String((res && (res.id || res.chapterId)) || $cJson),
                    mangaId: String((res && res.mangaId) || $mJson),
                    pages: pages,
                    headers: headers
                });
            })()
            """.trimIndent()
        )
        return parseChapterDetails(raw, mangaId, chapterId)
    }

    /**
     * Resolves HTTP headers (e.g. `Referer`, `User-Agent`, `Cookie`) for any image or page [url]
     * by running the extension's registered request interceptor.
     */
    suspend fun getHeadersForUrl(url: String): Map<String, String> {
        val urlJson = JSONObject.quote(url)
        val raw = runExtensionCall(
            """
            (async () => {
                let req = { url: $urlJson, method: 'GET', headers: {} };
                if (__pb_isV09) {
                    for (const entry of __pb_interceptors) {
                        if (entry.interceptor && typeof entry.interceptor.interceptRequest === 'function') {
                            req = await entry.interceptor.interceptRequest(req);
                        }
                    }
                } else if (__pb_ext && __pb_ext.requestManager && typeof __pb_ext.requestManager.__interceptRequest === 'function') {
                    req = await __pb_ext.requestManager.__interceptRequest(req);
                }
                return JSON.stringify((req && req.headers) || {});
            })()
            """.trimIndent()
        )
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        return buildMap {
            for (k in obj.keys()) {
                put(k, obj.optString(k))
            }
        }
    }

    /**
     * Reads a persisted state value for this extension.
     */
    fun getStateValue(key: String): String? = stateStore[key]

    /**
     * Sets (or removes when `null`) a state value for this extension and triggers persistence.
     */
    fun setStateValue(key: String, value: String?) {
        if (value == null) {
            stateStore.remove(key)
        } else {
            stateStore[key] = value
        }
        onStateChanged?.invoke()
    }

    /**
     * Returns a snapshot of all stored state entries for this extension.
     */
    fun getAllStateValues(): Map<String, String> = stateStore.toMap()

    private suspend fun runExtensionCall(callScript: String): String = vmMutex.withLock {
        withContext(vmDispatcher) {
            val qjs = qjsInstance ?: QuickJs.create(vmDispatcher).also {
                installHostBindings(it)
                qjsInstance = it
            }

            if (!isBootstrapped) {
                try {
                    val initDeferred = CompletableDeferred<String>()
                    qjs.function("__pb_resolve") { args ->
                        initDeferred.complete(args.getOrNull(0)?.toString() ?: "null")
                    }
                    qjs.function("__pb_reject") { args ->
                        val msg = args.getOrNull(0)?.toString() ?: "Unknown JS error"
                        initDeferred.completeExceptionally(RuntimeException(msg))
                    }

                    qjs.evaluate<Any?>(POLYFILLS_JS, asModule = false)
                    qjs.evaluate<Any?>(JsoupCheerioBridge.CHEERIO_JS_SHIM, asModule = false)
                    qjs.evaluate<Any?>(PAPERBACK_RUNTIME_JS, asModule = false)
                    qjs.evaluate<Any?>(scriptContent, asModule = false)

                    val sourceIdQuoted = JSONObject.quote(sourceInfo.id)
                    val isV09 = sourceInfo.apiVersion == PaperbackVersion.V0_9
                    qjs.evaluate<Any?>(
                        """
                        (async () => {
                            try {
                                globalThis.__pb_isV09 = $isV09;
                                globalThis.__pb_sourceId = $sourceIdQuoted;
                                let ext = null;
                                if (globalThis.__pb_isV09) {
                                    const srcObj = typeof source !== 'undefined' ? source : (globalThis.source || {});
                                    ext = srcObj[globalThis.__pb_sourceId];
                                    if (!ext) {
                                        for (const k of Object.keys(srcObj)) {
                                            if (srcObj[k] && typeof srcObj[k] === 'object' && typeof srcObj[k].getMangaDetails === 'function') {
                                                ext = srcObj[k];
                                                break;
                                            }
                                        }
                                    }
                                    if (!ext) {
                                        const cls = srcObj[globalThis.__pb_sourceId + 'Extension'];
                                        if (typeof cls === 'function') ext = new cls();
                                    }
                                    if (ext && typeof ext.initialise === 'function') {
                                        await ext.initialise();
                                    }
                                } else {
                                    const srcs = (typeof Sources !== 'undefined' ? Sources : null) || globalThis.Sources || {};
                                    let Cls = srcs[globalThis.__pb_sourceId];
                                    if (!Cls) {
                                        for (const k of Object.keys(srcs)) {
                                            if (typeof srcs[k] === 'function') {
                                                Cls = srcs[k];
                                                break;
                                            }
                                        }
                                    }
                                    if (typeof Cls === 'function') {
                                        ext = new Cls(globalThis.cheerio);
                                    } else if (Cls && typeof Cls === 'object') {
                                        ext = Cls;
                                    }
                                }
                                if (!ext) {
                                    throw new Error('Could not locate Paperback source "' + globalThis.__pb_sourceId + '" in bundle');
                                }
                                globalThis.__pb_ext = ext;
                                __pb_resolve('ok');
                            } catch (e) {
                                __pb_reject(e ? ((e.message || String(e)) + "\n" + (e.stack || "")) : "Unknown JS error");
                            }
                        })()
                        """.trimIndent(),
                        asModule = false
                    )
                    initDeferred.await()
                    isBootstrapped = true
                } catch (t: Throwable) {
                    runCatching { qjs.close() }
                    qjsInstance = null
                    isBootstrapped = false
                    throw t
                }
            }

            val callDeferred = CompletableDeferred<String>()
            qjs.function("__pb_resolve") { args ->
                callDeferred.complete(args.getOrNull(0)?.toString() ?: "null")
            }
            qjs.function("__pb_reject") { args ->
                val msg = args.getOrNull(0)?.toString() ?: "Unknown JS error"
                callDeferred.completeExceptionally(RuntimeException(msg))
            }
            qjs.evaluate<Any?>(
                """
                (async () => {
                    try {
                        const __res = await ($callScript);
                        __pb_resolve(__res === undefined || __res === null ? 'null' : String(__res));
                    } catch (e) {
                        __pb_reject(e ? ((e.message || String(e)) + "\n" + (e.stack || "")) : "Unknown JS error");
                    }
                })()
                """.trimIndent(),
                asModule = false
            )
            callDeferred.await()
        }
    }

    private fun installHostBindings(qjs: QuickJs) {
        val cheerioBridge = JsoupCheerioBridge()
        cheerioBridge.install(qjs)

        qjs.asyncFunction("__pb_http") { args ->
            val reqJson = args.getOrNull(0)?.toString() ?: "{}"
            withContext(Dispatchers.IO) {
                executeHttp(reqJson)
            }
        }

        qjs.asyncFunction("__pb_sleep") { args ->
            val seconds = (args.getOrNull(0) as? Number)?.toDouble() ?: 0.0
            if (seconds > 0) {
                delay((seconds * 1000).toLong())
            }
            null
        }

        qjs.function("__pb_getState") { args ->
            val key = args.getOrNull(0)?.toString().orEmpty()
            stateStore[key]
        }

        qjs.function("__pb_setState") { args ->
            val key = args.getOrNull(0)?.toString().orEmpty()
            val value = args.getOrNull(1)?.toString()
            if (value == null) {
                stateStore.remove(key)
            } else {
                stateStore[key] = value
            }
            onStateChanged?.invoke()
            null
        }

        qjs.asyncFunction("__pb_executeInWebView") { args ->
            val handler = webViewHandler
                ?: throw IllegalStateException("WebView execution is not available in headless runtime")
            val reqJson = args.getOrNull(0)?.toString() ?: "{}"
            handler.execute(reqJson)
        }

        qjs.function("__pb_decodeHtmlEntities") { args ->
            val text = args.getOrNull(0)?.toString().orEmpty()
            Parser.unescapeEntities(text, false)
        }

        qjs.function("__pb_base64Encode") { args ->
            val text = args.getOrNull(0)?.toString().orEmpty()
            Base64.getEncoder().encodeToString(text.toByteArray(Charsets.ISO_8859_1))
        }

        qjs.function("__pb_base64Decode") { args ->
            val text = args.getOrNull(0)?.toString().orEmpty()
            runCatching {
                String(Base64.getDecoder().decode(text), Charsets.ISO_8859_1)
            }.getOrDefault("")
        }

        qjs.function("__pb_log") { args ->
            // No-op or debug hook
            null
        }

        qjs.function("__pb_randomUUID") {
            java.util.UUID.randomUUID().toString()
        }

        qjs.function("__pb_md5Hex") { args ->
            val b64 = args.getOrNull(0)?.toString().orEmpty()
            val bytes = runCatching { Base64.getDecoder().decode(b64) }.getOrDefault(ByteArray(0))
            val digest = java.security.MessageDigest.getInstance("MD5").digest(bytes)
            buildString(digest.size * 2) {
                for (b in digest) {
                    val v = b.toInt() and 0xff
                    append("0123456789abcdef"[v ushr 4])
                    append("0123456789abcdef"[v and 0x0f])
                }
            }
        }

        qjs.function("__pb_aesCbcEncrypt") { args ->
            val key = Base64.getDecoder().decode(args.getOrNull(0)?.toString().orEmpty())
            val iv = Base64.getDecoder().decode(args.getOrNull(1)?.toString().orEmpty())
            val data = Base64.getDecoder().decode(args.getOrNull(2)?.toString().orEmpty())
            val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(
                javax.crypto.Cipher.ENCRYPT_MODE,
                javax.crypto.spec.SecretKeySpec(key, "AES"),
                javax.crypto.spec.IvParameterSpec(iv)
            )
            Base64.getEncoder().encodeToString(cipher.doFinal(data))
        }

        qjs.function("__pb_aesCbcDecrypt") { args ->
            val key = Base64.getDecoder().decode(args.getOrNull(0)?.toString().orEmpty())
            val iv = Base64.getDecoder().decode(args.getOrNull(1)?.toString().orEmpty())
            val data = Base64.getDecoder().decode(args.getOrNull(2)?.toString().orEmpty())
            val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(
                javax.crypto.Cipher.DECRYPT_MODE,
                javax.crypto.spec.SecretKeySpec(key, "AES"),
                javax.crypto.spec.IvParameterSpec(iv)
            )
            Base64.getEncoder().encodeToString(cipher.doFinal(data))
        }
    }

    private fun executeHttp(reqJson: String): String {
        val obj = JSONObject(reqJson)
        val rawUrl = obj.optString("url")
        val method = obj.optString("method", "GET").uppercase()

        val httpUrlBuilder = rawUrl.toHttpUrlOrNull()?.newBuilder()
            ?: throw IllegalArgumentException("Invalid URL: $rawUrl")

        val paramsObj = obj.optJSONObject("params")
        if (paramsObj != null) {
            for (key in paramsObj.keys()) {
                val v = paramsObj.opt(key)
                if (v is JSONArray) {
                    for (i in 0 until v.length()) {
                        httpUrlBuilder.addQueryParameter(key, v.optString(i))
                    }
                } else if (v != null && v != JSONObject.NULL) {
                    httpUrlBuilder.addQueryParameter(key, v.toString())
                }
            }
        }

        val headersMap = linkedMapOf<String, String>()
        val headersObj = obj.optJSONObject("headers")
        if (headersObj != null) {
            for (key in headersObj.keys()) {
                val v = headersObj.opt(key)
                if (v != null && v != JSONObject.NULL) {
                    headersMap[key] = v.toString()
                }
            }
        }
        if (headersMap.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
            headersMap["User-Agent"] = DEFAULT_USER_AGENT
        }

        // Cookies support
        val cookiesArr = obj.optJSONArray("cookies")
        if (cookiesArr != null && cookiesArr.length() > 0) {
            val cookieStr = buildString {
                for (i in 0 until cookiesArr.length()) {
                    val c = cookiesArr.optJSONObject(i) ?: continue
                    val name = c.optString("name")
                    val value = c.optString("value")
                    if (name.isNotBlank()) {
                        if (isNotEmpty()) append("; ")
                        append("$name=$value")
                    }
                }
            }
            if (cookieStr.isNotBlank()) {
                val existing = headersMap["Cookie"]
                headersMap["Cookie"] = if (existing.isNullOrBlank()) cookieStr else "$existing; $cookieStr"
            }
        }

        val bodyData = obj.opt("body")?.takeIf { it != JSONObject.NULL } ?: obj.opt("data")
        val contentType = headersMap.entries.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value
            ?: "application/json; charset=utf-8"

        val requestBody = when {
            method == "GET" || method == "HEAD" -> null
            bodyData == null || bodyData == JSONObject.NULL -> "".toRequestBody(contentType.toMediaTypeOrNull())
            bodyData is JSONObject || bodyData is JSONArray -> bodyData.toString().toRequestBody(contentType.toMediaTypeOrNull())
            else -> bodyData.toString().toRequestBody(contentType.toMediaTypeOrNull())
        }

        val request = Request.Builder()
            .url(httpUrlBuilder.build())
            .headers(headersMap.toHeaders())
            .method(method, requestBody)
            .build()

        httpClient.newCall(request).execute().use { response ->
            val bytes = response.body?.bytes() ?: ByteArray(0)
            val text = bytes.toString(Charsets.UTF_8)
            val base64 = Base64.getEncoder().encodeToString(bytes)
            val respHeaders = JSONObject()
            for ((k, v) in response.headers) {
                respHeaders.put(k, v)
            }
            val respCookies = JSONArray()
            for (setCookie in response.headers.values("Set-Cookie")) {
                val firstPart = setCookie.substringBefore(';').trim()
                val eq = firstPart.indexOf('=')
                if (eq > 0) {
                    respCookies.put(
                        JSONObject().apply {
                            put("name", firstPart.substring(0, eq).trim())
                            put("value", firstPart.substring(eq + 1).trim())
                            put("domain", response.request.url.host)
                            put("path", "/")
                        }
                    )
                }
            }
            return JSONObject().apply {
                put("status", response.code)
                put("url", response.request.url.toString())
                put("headers", respHeaders)
                put("cookies", respCookies)
                put("dataText", text)
                put("dataBase64", base64)
            }.toString()
        }
    }

    // ---- JSON Parsers ----

    private fun parseDiscoverSections(raw: String): List<PaperbackDiscoverSection> {
        val arr = JSONArray(raw)
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    PaperbackDiscoverSection(
                        id = o.optString("id"),
                        title = o.optString("title"),
                        subtitle = o.optString("subtitle").takeIf { it.isNotBlank() && it != "null" },
                        type = o.optString("type", "simpleCarousel")
                    )
                )
            }
        }
    }

    private fun parseSearchPage(raw: String): PaperbackSearchPage {
        val obj = JSONObject(raw)
        val arr = obj.optJSONArray("items") ?: JSONArray()
        val items = buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    PaperbackSearchItem(
                        mangaId = o.optString("mangaId"),
                        title = o.optString("title"),
                        imageUrl = o.optString("imageUrl"),
                        subtitle = o.optString("subtitle").takeIf { it.isNotBlank() && it != "null" },
                        contentRating = ContentRating.fromString(o.optString("contentRating")),
                        metadataJson = o.opt("metadata")?.takeIf { it != JSONObject.NULL }?.toString()
                    )
                )
            }
        }
        val meta = obj.opt("metadataJson")?.takeIf { it != JSONObject.NULL }?.toString()
        return PaperbackSearchPage(
            items = items,
            hasNextPage = obj.optBoolean("hasNextPage", meta != null),
            metadataJson = meta
        )
    }

    private fun parseSearchFilters(raw: String): List<PaperbackSearchFilter> {
        val arr = JSONArray(raw)
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val optsArr = o.optJSONArray("options") ?: JSONArray()
                val options = buildList {
                    for (j in 0 until optsArr.length()) {
                        val opt = optsArr.optJSONObject(j) ?: continue
                        add(
                            PaperbackFilterOption(
                                id = opt.optString("id"),
                                value = opt.optString("value")
                            )
                        )
                    }
                }
                add(
                    PaperbackSearchFilter(
                        id = o.optString("id"),
                        title = o.optString("title"),
                        type = o.optString("type", "dropdown"),
                        options = options,
                        valueJson = o.opt("value")?.takeIf { it != JSONObject.NULL }?.toString()
                    )
                )
            }
        }
    }

    private fun parseManga(raw: String, fallbackId: String): PaperbackManga {
        val o = JSONObject(raw)
        val tagsArr = o.optJSONArray("tags") ?: JSONArray()
        val tagGroups = buildList {
            for (i in 0 until tagsArr.length()) {
                val g = tagsArr.optJSONObject(i) ?: continue
                val tArr = g.optJSONArray("tags") ?: JSONArray()
                val tags = buildList {
                    for (j in 0 until tArr.length()) {
                        val t = tArr.optJSONObject(j) ?: continue
                        add(PaperbackTag(t.optString("id"), t.optString("label")))
                    }
                }
                add(PaperbackTagGroup(g.optString("id"), g.optString("label"), tags))
            }
        }
        val altArr = o.optJSONArray("additionalTitles") ?: JSONArray()
        val altTitles = buildList {
            for (i in 0 until altArr.length()) {
                val s = altArr.optString(i)
                if (s.isNotBlank()) add(s)
            }
        }
        return PaperbackManga(
            id = o.optString("id").ifBlank { fallbackId },
            title = o.optString("title"),
            imageUrl = o.optString("imageUrl"),
            subtitle = o.optString("subtitle").takeIf { it.isNotBlank() && it != "null" },
            synopsis = o.optString("synopsis").trim().takeIf { it.isNotBlank() && it != "null" },
            author = o.optString("author").takeIf { it.isNotBlank() && it != "null" },
            artist = o.optString("artist").takeIf { it.isNotBlank() && it != "null" },
            status = o.optString("status").takeIf { it.isNotBlank() && it != "null" },
            rating = if (o.has("rating") && !o.isNull("rating")) o.optDouble("rating") else null,
            contentRating = ContentRating.fromString(o.optString("contentRating")),
            tags = tagGroups,
            shareUrl = o.optString("shareUrl").takeIf { it.isNotBlank() && it != "null" },
            additionalTitles = altTitles
        )
    }

    private fun parseChapters(raw: String, fallbackMangaId: String): List<PaperbackChapter> {
        val arr = JSONArray(raw)
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    PaperbackChapter(
                        id = o.optString("id"),
                        mangaId = o.optString("mangaId").ifBlank { fallbackMangaId },
                        chapNum = o.optDouble("chapNum", 0.0),
                        volume = if (o.has("volume") && !o.isNull("volume")) o.optDouble("volume") else null,
                        title = o.optString("title").takeIf { it.isNotBlank() && it != "null" },
                        langCode = o.optString("langCode").takeIf { it.isNotBlank() && it != "null" },
                        publishDate = o.optString("publishDate").takeIf { it.isNotBlank() && it != "null" },
                        group = o.optString("group").takeIf { it.isNotBlank() && it != "null" },
                        sortingIndex = o.optInt("sortingIndex", i)
                    )
                )
            }
        }
    }

    private fun parseChapterDetails(
        raw: String,
        fallbackMangaId: String,
        fallbackChapterId: String
    ): PaperbackChapterDetails {
        val o = JSONObject(raw)
        val pagesArr = o.optJSONArray("pages") ?: JSONArray()
        val pages = buildList {
            for (i in 0 until pagesArr.length()) {
                val p = pagesArr.optString(i)
                if (p.isNotBlank()) add(p)
            }
        }
        val headersObj = o.optJSONObject("headers")
        val headers = buildMap {
            if (headersObj != null) {
                for (k in headersObj.keys()) {
                    put(k, headersObj.optString(k))
                }
            }
        }
        return PaperbackChapterDetails(
            id = o.optString("id").ifBlank { fallbackChapterId },
            mangaId = o.optString("mangaId").ifBlank { fallbackMangaId },
            pages = pages,
            headers = headers
        )
    }

    companion object {
        const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"

        val defaultHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .callTimeout(25, TimeUnit.SECONDS)
                .followRedirects(true)
                .build()
        }

        private val POLYFILLS_JS = """
            if (typeof globalThis.console === 'undefined') {
                globalThis.console = { log: function(){}, warn: function(){}, error: function(){}, info: function(){}, debug: function(){} };
            }
            if (typeof globalThis.atob === 'undefined') {
                globalThis.atob = function(s) { return __pb_base64Decode(String(s)); };
            }
            if (typeof globalThis.btoa === 'undefined') {
                globalThis.btoa = function(s) { return __pb_base64Encode(String(s)); };
            }
            function __pb_bytesToBase64(input) {
                if (typeof input === 'string') return __pb_base64Encode(input);
                let arr;
                if (input instanceof Uint8Array) {
                    arr = input;
                } else if (ArrayBuffer.isView(input)) {
                    arr = new Uint8Array(input.buffer, input.byteOffset, input.byteLength);
                } else if (input instanceof ArrayBuffer) {
                    arr = new Uint8Array(input);
                } else {
                    arr = new Uint8Array(0);
                }
                let bin = '';
                for (let i = 0; i < arr.length; i++) bin += String.fromCharCode(arr[i]);
                return __pb_base64Encode(bin);
            }
            if (typeof globalThis.crypto === 'undefined') {
                globalThis.crypto = {
                    randomUUID: function() { return __pb_randomUUID(); },
                    getRandomValues: function(arr) {
                        for (let i = 0; i < arr.length; i++) arr[i] = Math.floor(Math.random() * 256);
                        return arr;
                    }
                };
            }
            if (typeof globalThis.crypto.subtle === 'undefined') {
                globalThis.crypto.subtle = {
                    importKey: async function(format, keyData, algorithm, extractable, keyUsages) {
                        const name = typeof algorithm === 'string' ? algorithm : (algorithm && algorithm.name) || '';
                        return {
                            type: 'secret',
                            extractable: !!extractable,
                            algorithm: { name: String(name) },
                            usages: Array.isArray(keyUsages) ? keyUsages.slice() : [],
                            _rawBase64: __pb_bytesToBase64(keyData)
                        };
                    },
                    encrypt: async function(algorithm, key, data) {
                        const name = String(typeof algorithm === 'string' ? algorithm : (algorithm && algorithm.name) || '').toUpperCase();
                        if (name !== 'AES-CBC') {
                            throw new Error('Unsupported subtle.encrypt algorithm: ' + name);
                        }
                        const ivB64 = __pb_bytesToBase64(algorithm && algorithm.iv);
                        const dataB64 = __pb_bytesToBase64(data);
                        const outB64 = __pb_aesCbcEncrypt(key._rawBase64, ivB64, dataB64);
                        return __pb_base64ToArrayBuffer(outB64);
                    },
                    decrypt: async function(algorithm, key, data) {
                        const name = String(typeof algorithm === 'string' ? algorithm : (algorithm && algorithm.name) || '').toUpperCase();
                        if (name !== 'AES-CBC') {
                            throw new Error('Unsupported subtle.decrypt algorithm: ' + name);
                        }
                        const ivB64 = __pb_bytesToBase64(algorithm && algorithm.iv);
                        const dataB64 = __pb_bytesToBase64(data);
                        const outB64 = __pb_aesCbcDecrypt(key._rawBase64, ivB64, dataB64);
                        return __pb_base64ToArrayBuffer(outB64);
                    }
                };
            }
            if (typeof globalThis.Intl === 'undefined') {
                globalThis.Intl = {
                    DateTimeFormat: function() {
                        return {
                            format: function(d) { return new Date(d || Date.now()).toISOString().slice(0, 10); },
                            formatToParts: function(d) { return [{ type: 'literal', value: new Date(d || Date.now()).toISOString() }]; }
                        };
                    },
                    NumberFormat: function() {
                        return {
                            format: function(n) { return String(n); }
                        };
                    },
                    RelativeTimeFormat: function() {
                        return {
                            format: function(val, unit) { return val + ' ' + unit; }
                        };
                    },
                    Collator: function() {
                        return {
                            compare: function(a, b) { return String(a).localeCompare(String(b)); }
                        };
                    }
                };
            }
            if (typeof globalThis.setTimeout === 'undefined') {
                globalThis.setTimeout = function(fn, ms) {
                    __pb_sleep((ms || 0) / 1000).then(function() { try { fn(); } catch (_) {} });
                    return 0;
                };
                globalThis.clearTimeout = function() {};
            }
            if (typeof globalThis.TextEncoder === 'undefined') {
                globalThis.TextEncoder = class TextEncoder {
                    encode(str) {
                        const s = unescape(encodeURIComponent(String(str || '')));
                        const arr = new Uint8Array(s.length);
                        for (let i = 0; i < s.length; i++) arr[i] = s.charCodeAt(i);
                        return arr;
                    }
                };
            }
            if (typeof globalThis.TextDecoder === 'undefined') {
                globalThis.TextDecoder = class TextDecoder {
                    decode(buf) {
                        const arr = buf instanceof Uint8Array ? buf : new Uint8Array(buf || 0);
                        let bin = '';
                        for (let i = 0; i < arr.length; i++) bin += String.fromCharCode(arr[i]);
                        try { return decodeURIComponent(escape(bin)); } catch (_) { return bin; }
                    }
                };
            }
            if (typeof globalThis.URLSearchParams === 'undefined') {
                globalThis.URLSearchParams = class URLSearchParams {
                    constructor(init) {
                        this._entries = [];
                        if (typeof init === 'string') {
                            const s = init.startsWith('?') ? init.slice(1) : init;
                            if (s) {
                                for (const part of s.split('&')) {
                                    const eq = part.indexOf('=');
                                    const k = eq >= 0 ? decodeURIComponent(part.slice(0, eq).replace(/\+/g, ' ')) : decodeURIComponent(part);
                                    const v = eq >= 0 ? decodeURIComponent(part.slice(eq + 1).replace(/\+/g, ' ')) : '';
                                    this._entries.push([k, v]);
                                }
                            }
                        } else if (init && typeof init === 'object') {
                            for (const k of Object.keys(init)) this._entries.push([k, String(init[k])]);
                        }
                    }
                    append(k, v) { this._entries.push([String(k), String(v)]); }
                    set(k, v) { this.delete(k); this.append(k, v); }
                    delete(k) { this._entries = this._entries.filter(e => e[0] !== String(k)); }
                    get(k) { const f = this._entries.find(e => e[0] === String(k)); return f ? f[1] : null; }
                    getAll(k) { return this._entries.filter(e => e[0] === String(k)).map(e => e[1]); }
                    has(k) { return this._entries.some(e => e[0] === String(k)); }
                    toString() {
                        return this._entries.map(e => encodeURIComponent(e[0]) + '=' + encodeURIComponent(e[1])).join('&');
                    }
                };
            }
            if (typeof globalThis.URL === 'undefined') {
                globalThis.URL = class URL {
                    constructor(url, base) {
                        let full = String(url || '');
                        if (base && !/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(full)) {
                            const b = String(base).replace(/\/+$/, '');
                            full = full.startsWith('/') ? (b.match(/^[a-zA-Z]+:\/\/[^\/]+/)?.[0] || b) + full : b + '/' + full;
                        }
                        const m = full.match(/^([a-zA-Z][a-zA-Z0-9+.-]*:)\/\/([^\/?#]+)([^?#]*)(\?[^#]*)?(#.*)?$/);
                        this.protocol = m ? m[1] : 'https:';
                        this.host = m ? m[2] : '';
                        this.hostname = this.host.split(':')[0];
                        this.port = this.host.split(':')[1] || '';
                        this.origin = this.protocol + '//' + this.host;
                        this.pathname = (m && m[3]) ? m[3] : '/';
                        this.search = (m && m[4]) ? m[4] : '';
                        this.hash = (m && m[5]) ? m[5] : '';
                        this.searchParams = new URLSearchParams(this.search);
                    }
                    get href() {
                        const q = this.searchParams.toString();
                        return this.origin + this.pathname + (q ? '?' + q : '') + this.hash;
                    }
                    toString() { return this.href; }
                };
            }
        """.trimIndent()

        private val PAPERBACK_RUNTIME_JS = """
            function __pb_base64ToArrayBuffer(b64) {
                const bin = atob(b64 || '');
                const bytes = new Uint8Array(bin.length);
                for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
                return bytes.buffer;
            }

            // ---- Paperback 0.8 Global `App` ----
            var __pb_identity = (x) => x || {};
            globalThis.App = {
                createRequest: (obj) => Object.assign({ method: 'GET', headers: {}, params: {} }, obj),
                createMangaInfo: __pb_identity,
                createSourceManga: __pb_identity,
                createPartialSourceManga: __pb_identity,
                createChapter: __pb_identity,
                createChapterDetails: __pb_identity,
                createPagedResults: __pb_identity,
                createHomeSection: __pb_identity,
                createTag: __pb_identity,
                createTagSection: __pb_identity,
                createCookie: __pb_identity,
                createSearchField: __pb_identity,
                createByteArray: (data) => {
                    if (data instanceof Uint8Array) return data;
                    if (data instanceof ArrayBuffer) return new Uint8Array(data);
                    if (Array.isArray(data)) return new Uint8Array(data);
                    return new Uint8Array(0);
                },
                createSourceStateManager: () => ({
                    retrieve: async (key) => {
                        const v = __pb_getState(String(key));
                        if (v == null) return undefined;
                        try { return JSON.parse(v); } catch (_) { return v; }
                    },
                    store: async (key, val) => {
                        __pb_setState(String(key), val === undefined ? null : JSON.stringify(val));
                    },
                    keychain: {
                        retrieve: async (key) => {
                            const v = __pb_getState('sec_' + String(key));
                            if (v == null) return undefined;
                            try { return JSON.parse(v); } catch (_) { return v; }
                        },
                        store: async (key, val) => {
                            __pb_setState('sec_' + String(key), val === undefined ? null : JSON.stringify(val));
                        }
                    }
                }),
                createDUIBinding: __pb_identity,
                createDUIButton: __pb_identity,
                createDUIForm: __pb_identity,
                createDUINavigationButton: __pb_identity,
                createDUISection: __pb_identity,
                createDUISelect: __pb_identity,
                createDUISwitch: __pb_identity,
                createDUIInputField: __pb_identity,
                createDUIMultiselect: __pb_identity,
                createDUILabel: __pb_identity,
                createDUIHeader: __pb_identity,
                createRequestManager: (opts) => {
                    const interceptor = opts && opts.interceptor;
                    return {
                        getDefaultUserAgent: async () => ${JSONObject.quote(DEFAULT_USER_AGENT)},
                        __interceptRequest: async (request) => {
                            let req = Object.assign({ method: 'GET', headers: {}, params: {} }, request);
                            if (interceptor && typeof interceptor.interceptRequest === 'function') {
                                req = await interceptor.interceptRequest(req);
                            }
                            return req;
                        },
                        schedule: async (request, retryCount) => {
                            let req = Object.assign({ method: 'GET', headers: {}, params: {} }, request);
                            if (interceptor && typeof interceptor.interceptRequest === 'function') {
                                req = await interceptor.interceptRequest(req);
                            }
                            const rawRes = JSON.parse(await __pb_http(JSON.stringify(req)));
                            let res = {
                                data: rawRes.dataText,
                                status: rawRes.status,
                                headers: rawRes.headers || {},
                                rawData: new Uint8Array(__pb_base64ToArrayBuffer(rawRes.dataBase64)),
                                request: req
                            };
                            if (interceptor && typeof interceptor.interceptResponse === 'function') {
                                res = await interceptor.interceptResponse(res);
                            }
                            return res;
                        }
                    };
                }
            };

            // ---- Paperback 0.9 Global `Application` ----
            var __pb_interceptors = [];
            globalThis.Application = {
                registerInterceptor: (id, interceptor) => {
                    __pb_interceptors.push({ id: String(id), interceptor });
                },
                unregisterInterceptor: (id) => {
                    for (let i = __pb_interceptors.length - 1; i >= 0; i--) {
                        if (__pb_interceptors[i].id === String(id)) __pb_interceptors.splice(i, 1);
                    }
                },
                scheduleRequest: async (request) => {
                    let req = Object.assign({ method: 'GET', headers: {}, params: {} }, request);
                    for (const entry of __pb_interceptors) {
                        if (entry.interceptor && typeof entry.interceptor.interceptRequest === 'function') {
                            req = await entry.interceptor.interceptRequest(req);
                        }
                    }
                    const rawRes = JSON.parse(await __pb_http(JSON.stringify(req)));
                    let buf = __pb_base64ToArrayBuffer(rawRes.dataBase64);
                    let res = {
                        url: rawRes.url,
                        status: rawRes.status,
                        headers: rawRes.headers || {},
                        cookies: rawRes.cookies || []
                    };
                    for (const entry of __pb_interceptors) {
                        if (entry.interceptor && typeof entry.interceptor.interceptResponse === 'function') {
                            const intercepted = await entry.interceptor.interceptResponse(req, res, buf);
                            if (intercepted) buf = intercepted;
                        }
                    }
                    return [res, buf];
                },
                arrayBufferToUTF8String: (buf) => {
                    if (typeof buf === 'string') return buf;
                    return new TextDecoder().decode(buf);
                },
                arrayBufferToASCIIString: (buf) => {
                    if (typeof buf === 'string') return buf;
                    const arr = buf instanceof Uint8Array ? buf : new Uint8Array(buf || 0);
                    let out = '';
                    for (let i = 0; i < arr.length; i++) out += String.fromCharCode(arr[i] & 0x7f);
                    return out;
                },
                invalidateDiscoverSections: () => {},
                setRedirectHandler: () => {},
                filterMatureTitles: false,
                filterAdultTitles: false,
                base64Decode: (s) => atob(String(s || '')),
                base64Encode: (s) => btoa(String(s || '')),
                crypto_md5Hash: (input) => {
                    if (typeof input === 'string') {
                        const bytes = new TextEncoder().encode(input);
                        return __pb_md5Hex(__pb_bytesToBase64(bytes));
                    }
                    return __pb_md5Hex(__pb_bytesToBase64(input));
                },
                decodeHTMLEntities: (s) => __pb_decodeHtmlEntities(String(s || '')),
                getDefaultUserAgent: async () => ${JSONObject.quote(DEFAULT_USER_AGENT)},
                getState: (key) => {
                    const v = __pb_getState(String(key));
                    if (v == null) return undefined;
                    try { return JSON.parse(v); } catch (_) { return v; }
                },
                setState: (value, key) => {
                    __pb_setState(String(key), value === undefined ? null : JSON.stringify(value));
                },
                getSecureState: (key) => {
                    const v = __pb_getState('sec_' + String(key));
                    if (v == null) return undefined;
                    try { return JSON.parse(v); } catch (_) { return v; }
                },
                setSecureState: (value, key) => {
                    __pb_setState('sec_' + String(key), value === undefined ? null : JSON.stringify(value));
                },
                sleep: (seconds) => __pb_sleep(Number(seconds || 0)),
                formDidChange: () => {},
                executeInWebView: async (req) => {
                    const out = await __pb_executeInWebView(JSON.stringify(req || {}));
                    if (out == null) return undefined;
                    try { return JSON.parse(out); } catch (_) { return out; }
                },
                Selector: (fn) => fn,
                SelectorRegistry: class SelectorRegistry {}
            };

            // ---- Normalization helpers (0.8 & 0.9 -> unified JSON) ----
            function __pb_normalizePagedResults(res) {
                if (!res) return { items: [], hasNextPage: false, metadataJson: null };
                const rawItems = res.items || res.results || [];
                const items = rawItems.map(it => ({
                    mangaId: String(it.mangaId || it.id || it.name || ''),
                    title: String(it.title || it.name || it.label || ''),
                    imageUrl: String(it.imageUrl || it.image || ''),
                    subtitle: it.subtitle != null ? String(it.subtitle) : (it.supertitle != null ? String(it.supertitle) : null),
                    contentRating: String(it.contentRating || 'UNKNOWN'),
                    metadata: it.searchQuery !== undefined ? it.searchQuery : (it.metadata !== undefined ? it.metadata : null)
                }));
                const meta = res.metadata !== undefined ? res.metadata : null;
                return {
                    items: items,
                    hasNextPage: meta !== null && meta !== undefined,
                    metadataJson: (meta !== null && meta !== undefined) ? JSON.stringify(meta) : null
                };
            }

            function __pb_normalizeManga(res, fallbackId) {
                if (!res) return { id: fallbackId, title: '' };
                // 0.9 returns SourceManga { mangaId, mangaInfo }, 0.8 returns SourceManga { id, mangaInfo }
                const info = res.mangaInfo || res;
                const rawTags = info.tagGroups || info.tags || [];
                const tags = rawTags.map(g => ({
                    id: String(g.id || ''),
                    label: String(g.title || g.label || ''),
                    tags: (g.tags || []).map(t => ({
                        id: String(t.id || ''),
                        label: String(t.title || t.label || '')
                    }))
                }));
                return {
                    id: String(res.mangaId || res.id || fallbackId),
                    title: String(info.primaryTitle || (Array.isArray(info.titles) ? info.titles[0] : '') || info.title || ''),
                    imageUrl: String(info.thumbnailUrl || info.image || ''),
                    subtitle: info.subtitle != null ? String(info.subtitle) : null,
                    synopsis: info.synopsis != null ? String(info.synopsis) : (info.desc != null ? String(info.desc) : null),
                    author: info.author != null ? String(info.author) : null,
                    artist: info.artist != null ? String(info.artist) : null,
                    status: info.status != null ? String(info.status) : null,
                    rating: typeof info.rating === 'number' ? info.rating : null,
                    contentRating: String(info.contentRating || 'UNKNOWN'),
                    tags: tags,
                    shareUrl: info.shareUrl != null ? String(info.shareUrl) : null,
                    additionalTitles: Array.isArray(info.secondaryTitles) ? info.secondaryTitles : (Array.isArray(info.titles) ? info.titles.slice(1) : [])
                };
            }

            function __pb_normalizeChapter(c, fallbackMangaId, idx) {
                if (!c) return null;
                return {
                    id: String(c.chapterId || c.id || ''),
                    mangaId: String((c.sourceManga && c.sourceManga.mangaId) || c.mangaId || fallbackMangaId),
                    chapNum: typeof c.chapNum === 'number' ? c.chapNum : (Number(c.chapNum) || 0),
                    volume: typeof c.volume === 'number' ? c.volume : null,
                    title: c.title != null ? String(c.title) : (c.name != null ? String(c.name) : null),
                    langCode: c.langCode != null ? String(c.langCode) : null,
                    publishDate: c.publishDate != null ? String(c.publishDate) : (c.time != null ? String(c.time) : null),
                    group: c.version != null ? String(c.version) : (c.group != null ? String(c.group) : null),
                    sortingIndex: typeof c.sortingIndex === 'number' ? c.sortingIndex : idx
                };
            }

            function __pb_normalizeFilters(filters) {
                return (filters || []).map(f => ({
                    id: String(f.id || ''),
                    title: String(f.title || f.label || f.id || ''),
                    type: String(f.type || (Array.isArray(f.tags) ? 'tagSection' : 'dropdown')),
                    options: (f.options || f.tags || []).map(o => ({
                        id: String(o.id || ''),
                        value: String(o.value || o.label || o.id || '')
                    })),
                    value: f.value !== undefined ? f.value : null
                }));
            }
        """.trimIndent()
    }
}
