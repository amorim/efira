package com.efira.app.anatel

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

/**
 * Downloads the pre-processed all-Brazil Anatel binary cache (`anatel-sites.bin.xz`)
 * published daily by GitHub Actions on the `anatel-data` release.
 */
class AnatelCacheUpdater(private val context: Context) {
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.MINUTES)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    data class Manifest(
        val formatVersion: Int,
        val generatedAtSec: Long,
        val siteCount: Int,
        val ufCount: Int,
        val file: String,
        val size: Long,
        val sha256: String,
    )

    interface Listener {
        fun onPhase(phase: String, downloadedBytes: Long = 0L, totalBytes: Long = -1L, processedSites: Int = 0)
        fun isCancelled(): Boolean
    }

    /** Fetches `anatel-manifest.json` from the `anatel-data` GitHub Release. */
    fun fetchManifest(): Manifest {
        val req = Request.Builder()
            .url(MANIFEST_URL)
            .header("User-Agent", USER_AGENT)
            .header("Cache-Control", "no-cache")
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("Failed to fetch Anatel manifest (HTTP ${resp.code})")
            val o = JSONObject(resp.body.string())
            val formatVersion = o.optInt("formatVersion", 0)
            if (formatVersion != AnatelBinaryCodec.FORMAT_VERSION) {
                throw IOException("Unsupported cache format version $formatVersion")
            }
            val file = o.optString("file", "anatel-sites.bin.xz").trim()
            if (!SAFE_FILE.matches(file)) throw IOException("Unexpected cache filename: $file")
            return Manifest(
                formatVersion = formatVersion,
                generatedAtSec = o.optLong("generatedAt", 0L),
                siteCount = o.optInt("siteCount", 0),
                ufCount = o.optInt("ufCount", 0),
                file = file,
                size = o.optLong("size", -1L),
                sha256 = o.optString("sha256", "").lowercase(),
            )
        }
    }

    /**
     * Downloads, verifies SHA-256, and decodes the preloaded binary cache into [AnatelSite] records.
     */
    fun downloadAndDecode(manifest: Manifest, listener: Listener): Pair<AnatelBinaryCodec.Header, List<AnatelSite>> {
        checkCancelled(listener)
        listener.onPhase("Downloading Anatel cache…", 0L, manifest.size)

        val tempDir = File(context.cacheDir, "anatel").apply { mkdirs() }
        val binFile = File(tempDir, "anatel-sites-${System.nanoTime()}.bin.xz")
        try {
            val req = Request.Builder()
                .url(RELEASE_BASE + manifest.file)
                .header("User-Agent", USER_AGENT)
                .get()
                .build()

            val digest = MessageDigest.getInstance("SHA-256")
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("Cache download failed (HTTP ${resp.code})")
                val body = resp.body
                val total = if (manifest.size > 0L) manifest.size else body.contentLength()
                var downloaded = 0L
                var lastReport = 0L
                body.byteStream().use { input ->
                    binFile.outputStream().buffered(64 * 1024).use { output ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            checkCancelled(listener)
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                            digest.update(buf, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastReport >= 200L) {
                                lastReport = now
                                listener.onPhase("Downloading Anatel cache…", downloaded, total)
                            }
                        }
                    }
                }
                listener.onPhase("Verifying archive…", downloaded, total)
            }

            if (manifest.sha256.isNotEmpty()) {
                val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                if (actualSha != manifest.sha256) {
                    throw IOException("Anatel cache checksum mismatch")
                }
            }

            checkCancelled(listener)
            listener.onPhase("Decompressing & decoding sites…")
            val sites = ArrayList<AnatelSite>(manifest.siteCount.coerceAtLeast(1024))
            var lastReport = 0L
            val header = binFile.inputStream().use { input ->
                AnatelBinaryCodec.decodeXzStream(
                    input = input,
                    onSite = { site ->
                        sites.add(site)
                        val count = sites.size
                        if ((count and 0x3FF) == 0) {
                            checkCancelled(listener)
                            val now = System.currentTimeMillis()
                            if (now - lastReport >= 250L) {
                                lastReport = now
                                listener.onPhase("Decoding sites ($count)…", processedSites = count)
                            }
                        }
                    },
                )
            }
            return header to sites
        } finally {
            binFile.delete()
        }
    }

    private fun checkCancelled(listener: Listener) {
        if (listener.isCancelled()) throw CancellationException("Cancelled")
    }

    companion object {
        const val RELEASE_BASE = "https://github.com/amorim/efira/releases/download/anatel-data/"
        const val MANIFEST_URL = RELEASE_BASE + "anatel-manifest.json"
        private const val USER_AGENT = "Efira (Android)"
        private val SAFE_FILE = Regex("^[A-Za-z0-9._-]+$")
    }
}
