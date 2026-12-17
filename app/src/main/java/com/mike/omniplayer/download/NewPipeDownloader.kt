package com.mike.omniplayer.download

import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import java.io.IOException
import java.util.concurrent.TimeUnit
import org.schabi.newpipe.extractor.downloader.Request as NPRequest
import org.schabi.newpipe.extractor.downloader.Response as NPResponse

/**
 * NewPipeExtractor has no HTTP client of its own - every request it makes goes through
 * this abstract [Downloader] class, which we back with OkHttp.
 *
 * NOTE ON VERSION DRIFT: this mirrors the shape of NewPipe's own DownloaderImpl, but
 * NewPipeExtractor's exact Request/Response API has shifted slightly across releases as
 * they've added poToken support. If this file fails to compile against whatever version
 * you end up on (see build.gradle.kts), open the Downloader/Request/Response classes from
 * the library's source (they're short) and adjust the couple of method calls below to
 * match - the overall approach won't change.
 */
class NewPipeDownloader private constructor() : Downloader() {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    companion object {
        // Reused for the actual download step too (see YouTubeDownloadHelper) - YouTube's
        // CDN links are sensitive to a matching User-Agent between extraction and download.
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

        @Volatile
        private var instance: NewPipeDownloader? = null

        fun getInstance(): NewPipeDownloader =
            instance ?: synchronized(this) {
                instance ?: NewPipeDownloader().also { instance = it }
            }
    }

    @Throws(IOException::class, ReCaptchaException::class)
    override fun execute(request: NPRequest): NPResponse {
        val body = request.dataToSend()?.toRequestBody(null)

        val builder = okhttp3.Request.Builder()
            .method(request.httpMethod(), body)
            .url(request.url())
            .header("User-Agent", USER_AGENT)

        for ((name, values) in request.headers()) {
            if (values.isEmpty()) continue
            builder.removeHeader(name)
            if (values.size == 1) {
                builder.header(name, values[0])
            } else {
                values.forEach { builder.addHeader(name, it) }
            }
        }

        client.newCall(builder.build()).execute().use { response ->
            if (response.code == 429) {
                throw ReCaptchaException("Rate-limited / challenged by ${request.url()}", request.url())
            }
            return NPResponse(
                response.code,
                response.message,
                response.headers.toMultimap(),
                response.body?.string(),
                response.request.url.toString()
            )
        }
    }
}
