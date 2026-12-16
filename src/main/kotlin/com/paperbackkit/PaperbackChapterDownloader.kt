package com.paperbackkit

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.Headers.Companion.toHeaders
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException

/**
 * Downloads all pages of a [PaperbackChapterDetails] into a local directory,
 * emitting reactive [DownloadStatus] updates.
 */
object PaperbackChapterDownloader {

    fun downloadChapter(
        details: PaperbackChapterDetails,
        outputDir: File,
        httpClient: OkHttpClient = PaperbackJsRuntime.defaultHttpClient
    ): Flow<DownloadStatus> = flow {
        emit(DownloadStatus.Starting)
        try {
            if (!outputDir.exists()) {
                outputDir.mkdirs()
            }
            val pages = details.pages
            if (pages.isEmpty()) {
                emit(DownloadStatus.Completed(outputDir, emptyList()))
                return@flow
            }

            val downloadedFiles = ArrayList<File>(pages.size)
            val total = pages.size
            val headers = buildMap {
                put("User-Agent", PaperbackJsRuntime.DEFAULT_USER_AGENT)
                putAll(details.headers)
            }.toHeaders()

            pages.forEachIndexed { index, url ->
                val request = Request.Builder()
                    .url(url)
                    .headers(headers)
                    .get()
                    .build()

                val bytes = httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("HTTP ${response.code} downloading page ${index + 1}: $url")
                    }
                    response.body?.bytes() ?: throw IOException("Empty body for page ${index + 1}")
                }

                val ext = guessExtension(url)
                val fileName = "%03d.%s".format(index + 1, ext)
                val outFile = File(outputDir, fileName)
                outFile.writeBytes(bytes)
                downloadedFiles.add(outFile)

                val completed = index + 1
                emit(
                    DownloadStatus.Downloading(
                        completedPages = completed,
                        totalPages = total,
                        progress = completed.toFloat() / total.toFloat()
                    )
                )
            }

            emit(DownloadStatus.Completed(outputDir, downloadedFiles))
        } catch (t: Throwable) {
            emit(DownloadStatus.Error(t))
        }
    }.flowOn(Dispatchers.IO)

    private fun guessExtension(url: String): String {
        val path = url.substringBefore('?').substringBefore('#')
        val ext = path.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "jpg", "jpeg", "png", "webp", "gif", "avif" -> ext
            else -> "jpg"
        }
    }
}
