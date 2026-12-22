package com.efira.app.anatel

import android.content.Context
import android.util.Log
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Downloads Anatel Licenciamento per-state (UF) ZIP exports and streams the contained CSV
 * line-by-line into aggregated [AnatelSite] records without loading the full CSV into memory.
 */
class AnatelDownloader(private val context: Context) {
    private val cookies = HashMap<String, MutableList<Cookie>>()

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.MINUTES)
        .writeTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .cookieJar(object : CookieJar {
            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                synchronized(this@AnatelDownloader.cookies) {
                    val list = this@AnatelDownloader.cookies.getOrPut(url.host) { mutableListOf() }
                    for (c in cookies) {
                        list.removeAll { it.name == c.name }
                        list.add(c)
                    }
                }
            }

            override fun loadForRequest(url: HttpUrl): List<Cookie> =
                synchronized(this@AnatelDownloader.cookies) {
                    this@AnatelDownloader.cookies[url.host]?.toList().orEmpty()
                }
        })
        .build()

    interface Listener {
        fun onPhase(phase: String, downloadedBytes: Long = 0L, totalBytes: Long = -1L, processedSites: Int = 0)
        fun isCancelled(): Boolean
    }

    /** Downloads, extracts, and parses one Brazilian state (UF) in one step. */
    fun downloadAndProcessUf(uf: String, listener: Listener): List<AnatelSite> {
        val zipFile = downloadUfZip(uf, listener)
        return processUfZip(uf, zipFile, listener)
    }

    /** Stage 1: Requests the Anatel export and downloads the state ZIP to a temp file. */
    fun downloadUfZip(uf: String, listener: Listener): File {
        checkCancelled(listener)
        listener.onPhase("Requesting $uf export…")

        val redirectUrl = requestExportUrl(uf)
        checkCancelled(listener)

        val tempDir = File(context.cacheDir, "anatel").apply { mkdirs() }
        val zipFile = File(tempDir, "licenciamento_${uf}_${System.nanoTime()}.zip")
        try {
            downloadZip(redirectUrl, zipFile, uf, listener)
            checkCancelled(listener)
            return zipFile
        } catch (t: Throwable) {
            zipFile.delete()
            throw t
        }
    }

    /** Stage 2: Streams the downloaded state ZIP/CSV into aggregated [AnatelSite] records and deletes the ZIP. */
    fun processUfZip(uf: String, zipFile: File, listener: Listener): List<AnatelSite> {
        try {
            checkCancelled(listener)
            listener.onPhase("Processing $uf…")
            return parseZipStreaming(zipFile, uf, listener)
        } finally {
            zipFile.delete()
        }
    }

    private fun requestExportUrl(uf: String): String {
        val form = FormBody.Builder()
            .add("fa_freq1", "0")
            .add("fa_freq2", "0")
            .add("fa_gsearch", "1")
            .add("fa_lat", "0")
            .add("fa_lon", "0")
            .add("fa_dist", "")
            .add("fa_uf", "")
            .add("skip", "0")
            .add("filter", "1")
            .add("rpp", "50")
            .add("wfid", "licencas")
            .add("view", "0")
        for (i in 0..39) {
            form.add("sort_$i", "0")
            form.add("fc_$i", if (i == 8) uf else "")
        }

        val req = Request.Builder()
            .url(URL_EXPORT)
            .header("User-Agent", USER_AGENT)
            .post(form.build())
            .build()

        http.newCall(req).execute().use { resp ->
            val body = resp.body.string().trim()
            Log.d(TAG, "POST export $uf -> HTTP ${resp.code}, len=${body.length}, preview=${body.take(200)}")
            if (!resp.isSuccessful) throw IOException("Anatel export request failed for $uf (HTTP ${resp.code})")
            val json = runCatching { JSONObject(body) }.getOrElse {
                throw IOException("Unexpected Anatel response for $uf: ${body.take(120)}")
            }
            val redirect = json.optString("redirectUrl", "").trim()
            if (redirect.isEmpty()) throw IOException("Anatel did not return a download URL for $uf")
            return if (redirect.startsWith("http", ignoreCase = true)) redirect else BASE_URL + redirect
        }
    }

    private fun downloadZip(url: String, target: File, uf: String, listener: Listener) {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()

        http.newCall(req).execute().use { resp ->
            Log.d(TAG, "GET zip $uf -> HTTP ${resp.code}, contentLength=${resp.body.contentLength()}, contentType=${resp.header("Content-Type")}")
            if (!resp.isSuccessful) throw IOException("ZIP download failed for $uf (HTTP ${resp.code})")
            val body = resp.body
            val total = body.contentLength()
            var downloaded = 0L
            var lastReport = 0L
            body.byteStream().use { input ->
                target.outputStream().buffered(64 * 1024).use { output ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        checkCancelled(listener)
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastReport >= 350L) {
                            lastReport = now
                            listener.onPhase("Downloading $uf…", downloaded, total)
                        }
                    }
                }
            }
            listener.onPhase("Downloading $uf…", downloaded, total)
        }
    }

    private fun parseZipStreaming(zipFile: File, uf: String, listener: Listener): List<AnatelSite> {
        val byStation = HashMap<Long, SpectrumAggregator.StationAccumulator>(4096)
        val internPool = HashMap<String, String>(2048)
        val intern: (String) -> String = { s ->
            if (s.isEmpty()) "" else internPool.getOrPut(s) { s }
        }
        var linesRead = 0L
        var lastReport = 0L

        ZipInputStream(zipFile.inputStream().buffered(64 * 1024)).use { zis ->
            val entry = zis.nextEntry ?: throw IOException("Empty ZIP archive for $uf")
            if (entry.isDirectory) throw IOException("Unexpected directory in ZIP for $uf")
            val reader = BufferedReader(InputStreamReader(zis, Charsets.UTF_8), 64 * 1024)
            val headerLine = reader.readLine() ?: throw IOException("Empty CSV for $uf")
            val header = AnatelCsvParser.parseHeader(headerLine)
                ?: throw IOException("Unrecognized Anatel CSV header for $uf")

            while (true) {
                if ((linesRead and 0x3FFL) == 0L) checkCancelled(listener)
                val line = reader.readLine() ?: break
                linesRead++
                val row = AnatelCsvParser.parseLine(line, header, uf)
                if (row != null) {
                    byStation.getOrPut(row.stationId) { SpectrumAggregator.StationAccumulator(row.stationId) }
                        .add(row, intern)
                }
                val now = System.currentTimeMillis()
                if (now - lastReport >= 400L) {
                    lastReport = now
                    listener.onPhase("Parsing $uf (${byStation.size} sites)…", processedSites = byStation.size)
                }
            }
        }

        internPool.clear()
        checkCancelled(listener)
        listener.onPhase("Aggregating $uf spectrum & sectors…", processedSites = byStation.size)

        val sites = ArrayList<AnatelSite>(byStation.size)
        val it = byStation.values.iterator()
        while (it.hasNext()) {
            checkCancelled(listener)
            val acc = it.next()
            it.remove() // Free accumulator immediately as we build the compact site
            acc.buildSite()?.let(sites::add)
        }
        return sites
    }

    private fun checkCancelled(listener: Listener) {
        if (listener.isCancelled()) throw CancellationException("Anatel sync cancelled by user")
    }

    companion object {
        private const val TAG = "AnatelSync"
        private const val BASE_URL = "https://sistemas.anatel.gov.br"
        private const val URL_EXPORT = "$BASE_URL/se/public/view/b/export_licenciamento.php"
        private const val USER_AGENT = "Efira (Android)"
    }
}
