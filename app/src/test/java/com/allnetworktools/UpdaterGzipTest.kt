package com.allnetworktools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.allnetworktools.update.AppUpdater
import com.allnetworktools.update.GzipApk
import com.allnetworktools.update.UpdateInfo
import com.allnetworktools.update.UpdateState
import com.allnetworktools.update.gunzip
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Collections
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The gzip copy of the APK: preferred by the updater, checked, limited, and never needed for an update to work. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "fr")
class UpdaterGzipTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val updater = AppUpdater(context, "0.1")
    private val dir = File(context.cacheDir, "updates")

    // ---- choice of the asset -------------------------------------------------------------------------

    private val base = "https://github.com/ToftMalone/All-Radio-Tools/releases/download/v0.2/"

    private fun asset(name: String, size: Int, digest: String?, url: String = base + name) =
        """{"name":"$name","size":$size,"browser_download_url":"$url","digest":${digest?.let { "\"sha256:$it\"" }}}"""

    private fun release(vararg assets: String) =
        """{"tag_name":"v0.2","draft":false,"prerelease":false,"body":"Notes","assets":[${assets.joinToString(",")}]}"""

    private val apkAsset = asset("AllRadioTools-v0.2.apk", 18_000, "aaa")
    private val gzAsset = asset("AllRadioTools-v0.2.apk.gz", 7_000, "bbb")

    @Test fun prefersTheGzipCopyWhateverTheOrder() {
        for (json in listOf(release(apkAsset, gzAsset), release(gzAsset, apkAsset))) {
            val info = updater.parse(json)!!
            assertEquals(GzipApk(base + "AllRadioTools-v0.2.apk.gz", "bbb", 18_000L), info.gzip)
            // The size shown is that of the download; the APK keeps its own address and fingerprint.
            assertEquals(7_000L, info.sizeBytes)
            assertEquals(base + "AllRadioTools-v0.2.apk", info.apkUrl)
            assertEquals("aaa", info.sha256)
            val plain = info.plain()
            assertNull(plain.gzip)
            assertEquals(18_000L, plain.sizeBytes)
        }
    }

    @Test fun ignoresAMissingOtherOrForeignGzip() {
        for (json in listOf(
            release(apkAsset),
            release(apkAsset, asset("mapping.txt.gz", 10, "ccc")),
            release(apkAsset, asset("Other.apk.gz", 10, "ccc")),
            release(apkAsset, asset("AllRadioTools-v0.2.apk.gz", 10, "ccc", url = "https://evil.example.com/a.apk.gz")),
        )) {
            val info = updater.parse(json)!!
            assertNull(info.gzip)
            assertEquals(18_000L, info.sizeBytes)
        }
        // The gzip copy alone is not a release.
        assertNull(updater.parse(release(gzAsset)))
        assertNull(updater.parse(release(apkAsset, asset("AllRadioTools-v0.2.apk.gz", 10, null)))!!.gzip!!.sha256)
    }

    /** Versions already installed take the first asset ending in ".apk" (their rule, copied here): still the APK. */
    @Test fun olderVersionsStillFindTheApk() {
        for (json in listOf(release(apkAsset, gzAsset), release(gzAsset, apkAsset))) {
            val assets = JSONObject(json).getJSONArray("assets")
            val taken = (0 until assets.length()).map { assets.getJSONObject(it) }.first { it.getString("name").endsWith(".apk", true) }
            assertEquals("AllRadioTools-v0.2.apk", taken.getString("name"))
        }
    }

    // ---- unpacking -----------------------------------------------------------------------------------

    private fun gzip(data: ByteArray): ByteArray = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(data) } }.toByteArray()

    private fun sha256(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    /** Part noise, part zeros, longer than the buffers used. */
    private val apk = Random(7).nextBytes(150_000) + ByteArray(150_000)

    @Test fun unpacksTheSameBytesUpToTheLimit() {
        val gz = File.createTempFile("update", ".gz").apply { writeBytes(gzip(apk)) }
        val out = File.createTempFile("update", ".apk")
        gunzip(gz, out, apk.size.toLong())
        assertArrayEquals(apk, out.readBytes())
        assertThrows(IOException::class.java) { gunzip(gz, out, apk.size - 1L) }
        assertTrue(out.length() < apk.size)
        gz.delete(); out.delete()
    }

    @Test fun stopsAGzipBomb() {
        val gz = File.createTempFile("bomb", ".gz").apply { writeBytes(gzip(ByteArray(20_000_000))) }
        val out = File.createTempFile("bomb", ".apk")
        assertTrue(gz.length() < 100_000)
        assertThrows(IOException::class.java) { gunzip(gz, out, 1_000_000) }
        assertTrue(out.length() <= 1_000_000)
        gz.delete(); out.delete()
    }

    // ---- download ------------------------------------------------------------------------------------

    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val asked: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @After fun stopServer() = server.close()

    /** Serves [files] by path on this machine; anything else is a 404. */
    private fun serve(files: Map<String, ByteArray>) = thread(isDaemon = true) {
        while (!server.isClosed) {
            val s = runCatching { server.accept() }.getOrNull() ?: break
            runCatching {
                s.use {
                    val input = it.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val path = input.readLine().split(' ')[1]
                    while (!input.readLine().isNullOrEmpty()) Unit
                    asked += path
                    val body = files[path]
                    val head = if (body == null) "HTTP/1.1 404 Not Found" else "HTTP/1.1 200 OK"
                    val o = it.getOutputStream()
                    o.write("$head\r\nContent-Length: ${body?.size ?: 0}\r\nConnection: close\r\n\r\n".toByteArray())
                    if (body != null) o.write(body)
                    o.flush()
                }
            }
        }
    }

    private fun info(gz: ByteArray, gzSha: String? = sha256(gz), apkSha: String? = sha256(apk), apkBytes: Long = apk.size.toLong()): UpdateInfo {
        val url = "http://127.0.0.1:${server.localPort}"
        return UpdateInfo("0.2", "v0.2", "Notes", "$url/a.apk", gz.size.toLong(), apkSha, GzipApk("$url/a.apk.gz", gzSha, apkBytes))
    }

    /** Downloads [info]; the install then stops at the Android permission, not granted here, with the APK ready. */
    private fun assertDownloads(info: UpdateInfo, vararg paths: String) {
        runBlocking { updater.downloadAndInstall(info) }
        assertEquals(paths.toList(), asked.toList())
        val used = if (paths.last().endsWith(".gz")) info else info.plain()
        assertEquals(UpdateState.NeedsPermission(used), updater.state.value)
        assertEquals(listOf("AllRadioTools-v0.2.apk"), dir.list()!!.toList())
        assertArrayEquals(apk, File(dir, "AllRadioTools-v0.2.apk").readBytes())
    }

    @Test fun downloadsOnlyTheGzipCopyWhenItIsGood() {
        val gz = gzip(apk)
        serve(mapOf("/a.apk" to apk, "/a.apk.gz" to gz))
        assertDownloads(info(gz), "/a.apk.gz")
    }

    @Test fun aReleaseWithoutGzipDownloadsTheApk() {
        serve(mapOf("/a.apk" to apk))
        assertDownloads(info(gzip(apk)).plain(), "/a.apk")
    }

    @Test fun missingGzipFallsBackToTheApk() {
        serve(mapOf("/a.apk" to apk))
        assertDownloads(info(gzip(apk)), "/a.apk.gz", "/a.apk")
    }

    @Test fun wrongFingerprintFallsBackToTheApk() {
        val gz = gzip(apk)
        serve(mapOf("/a.apk" to apk, "/a.apk.gz" to gz))
        assertDownloads(info(gz, gzSha = "00"), "/a.apk.gz", "/a.apk")
    }

    @Test fun corruptGzipFallsBackToTheApk() {
        val gz = gzip(apk).let { it.copyOf(it.size / 2) }
        serve(mapOf("/a.apk" to apk, "/a.apk.gz" to gz))
        assertDownloads(info(gz), "/a.apk.gz", "/a.apk")
    }

    @Test fun tooLargeGzipFallsBackToTheApk() {
        val gz = gzip(apk + ByteArray(1))
        serve(mapOf("/a.apk" to apk, "/a.apk.gz" to gz))
        // Without the fingerprint of the APK, only the size can tell.
        assertDownloads(info(gz, apkSha = null), "/a.apk.gz", "/a.apk")
    }

    @Test fun anotherApkInsideTheGzipFallsBackToTheApk() {
        val gz = gzip(apk.copyOf().also { it[0] = (it[0] + 1).toByte() })
        serve(mapOf("/a.apk" to apk, "/a.apk.gz" to gz))
        assertDownloads(info(gz), "/a.apk.gz", "/a.apk")
    }

    @Test fun failsWhenTheApkIsBadToo() {
        val gz = gzip(apk)
        serve(mapOf("/a.apk" to apk))
        val info = info(gz, apkSha = "00")
        runBlocking { updater.downloadAndInstall(info) }
        val s = updater.state.value as UpdateState.Failed
        // « Réessayer » starts again from the gzip copy.
        assertEquals(info, s.info)
        assertFalse(File(dir, "AllRadioTools-v0.2.apk").exists())
    }
}
