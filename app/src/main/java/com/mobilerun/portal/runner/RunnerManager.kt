package com.mobilerun.portal.runner

import android.content.Context
import android.util.Log
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.mobilerun.portal.api.ApiResponse
import okhttp3.OkHttpClient
import okhttp3.Request
import org.java_websocket.client.WebSocketClient
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Bộ chạy kịch bản RunDroid ngay trên máy ("máy là server, bên ngoài chỉ gọi vào").
 *
 * Server (worker RunDroid) gửi `runner/start` qua chính WebSocket reverse: kịch bản + tham số + đường tải gói mã runtime
 * (Python, đúng mã đang chạy trên server, theo sha256). Máy tải gói một lần mỗi phiên bản, chạy runtime trong Python nhúng
 * (Chaquopy): đọc màn hình / chạm gọi thẳng [Host.runnerDispatch] (ActionDispatcher, cùng tiến trình) — không kéo cây giao
 * diện về server mỗi bước. Sự kiện gửi lên bằng `runner/events` (gộp), lệnh điều khiển xuống bằng `runner/control`.
 *
 * Thụ động: không có job thì không làm gì (GenFarmer / ROM không bị ảnh hưởng). Python chỉ khởi động khi có job đầu tiên.
 */
object RunnerManager {
    const val PROTOCOL = 1
    private const val TAG = "GenagentRunner"
    private const val BUNDLE_DIR = "rdrunner"
    private const val KEEP_BUNDLES = 2

    /** Phần của ReverseConnectionService mà bộ chạy cần. */
    interface Host {
        val runnerContext: Context

        /** Một lệnh Portal ({"id","method","params"}) chạy ngay trên máy → JSON phản hồi như qua hub. */
        fun runnerDispatch(requestJson: String): String

        /** Gửi một tin lên hub qua WebSocket reverse đang mở. */
        fun runnerSend(text: String): Boolean

        /** Địa chỉ http(s) tới `path` trên chính hub đang nối (giữ query `phone=` của địa chỉ nối). */
        fun runnerUrl(path: String): String?

        /** Header xác thực như khi nối hub (Bearer token của máy). */
        fun runnerAuthHeaders(): Map<String, String>
    }

    /** Đối tượng Python gọi vào (Chaquopy gọi được hàm public của lớp Kotlin). */
    class Bridge(private val host: Host) {
        fun dispatch(requestJson: String): String = host.runnerDispatch(requestJson)

        fun send(text: String): Boolean = host.runnerSend(text)
    }

    // start: tải gói + khởi động Python có thể lâu → luồng riêng, để lệnh điều khiển (dừng / xác nhận) không phải chờ.
    private val startExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "rdrunner-start") }
    private val deliverExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "rdrunner-deliver") }
    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var boot: PyObject? = null

    fun isRunnerMethod(normalizedMethod: String): Boolean = normalizedMethod.startsWith("runner/")

    /** Tin `runner/…` từ server. Có id thì trả lời (success / error) trên đúng kết nối đó. */
    fun handle(host: Host, client: WebSocketClient, method: String, id: Any?, params: JSONObject) {
        val executor = if (method == "runner/start") startExecutor else deliverExecutor
        executor.submit {
            val response: ApiResponse =
                try {
                    when (method) {
                        "runner/start" -> ApiResponse.Success(start(host, params))
                        else -> ApiResponse.Success(if (deliver(method, params)) "ok" else "no_job")
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "$method failed", t)
                    ApiResponse.Error("runner: ${t.javaClass.simpleName}: ${t.message ?: ""}".take(500))
                }
            if (id != null) {
                try {
                    if (client.isOpen) client.send(response.toJson(id))
                } catch (e: Exception) {
                    Log.w(TAG, "reply $method failed", e)
                }
            }
        }
    }

    /** WebSocket vừa nối lại: job đang chạy gửi lại sự kiện / lời gọi / kết quả server chưa xác nhận. */
    fun onReconnect() {
        val b = boot ?: return
        deliverExecutor.submit {
            try {
                b.callAttr("on_reconnect")
            } catch (t: Throwable) {
                Log.w(TAG, "on_reconnect failed", t)
            }
        }
    }

    private fun start(host: Host, params: JSONObject): String {
        val runId = params.getString("run_id")
        val bundle = params.getJSONObject("bundle")
        val sha = bundle.getString("sha256").lowercase()
        require(sha.matches(Regex("[0-9a-f]{64}"))) { "sha256 không hợp lệ" }
        val dir = ensureBundle(host, sha, bundle.getString("path"))
        val b = python(host.runnerContext)
        val device = b.callAttr("load", dir.absolutePath, sha)
        val job = JSONObject().put("run_id", runId).put("job", params.getJSONObject("job")).toString()
        val state = device.callAttr("start", job, Bridge(host)).toString()
        Log.i(TAG, "job $runId: $state (bundle ${sha.take(12)})")
        return state
    }

    private fun deliver(method: String, params: JSONObject): Boolean {
        val b = boot ?: return false
        return b.callAttr("deliver", method, params.toString()).toBoolean()
    }

    @Synchronized
    private fun python(context: Context): PyObject {
        boot?.let { return it }
        if (!Python.isStarted()) Python.start(AndroidPlatform(context.applicationContext))
        return Python.getInstance().getModule("rdboot").also { boot = it }
    }

    // ---- gói mã runtime -----------------------------------------------------------------------------------------
    private fun ensureBundle(host: Host, sha: String, path: String): File {
        require(path.startsWith("/v1/device-hub/runner/bundle/")) { "đường tải gói không hợp lệ" }
        val root = File(host.runnerContext.filesDir, BUNDLE_DIR)
        val dir = File(root, sha)
        if (File(dir, ".ok").isFile) return dir
        val url = host.runnerUrl(path) ?: throw IllegalStateException("chưa có địa chỉ hub")
        root.mkdirs()
        val tmp = File(root, "$sha.zip.part")
        val req = Request.Builder().url(url).apply { host.runnerAuthHeaders().forEach { (k, v) -> header(k, v) } }.build()
        http.newCall(req).execute().use { resp ->
            check(resp.isSuccessful) { "tải gói runtime lỗi HTTP ${resp.code}" }
            val body = resp.body ?: throw IllegalStateException("gói runtime rỗng")
            FileOutputStream(tmp).use { out -> body.byteStream().copyTo(out) }
        }
        val got = sha256(tmp)
        if (got != sha) {
            tmp.delete()
            throw IllegalStateException("gói runtime sai sha256 ($got)")
        }
        dir.deleteRecursively()
        unzip(tmp, dir)
        tmp.delete()
        File(dir, ".ok").writeText(sha)
        prune(root, keep = sha)
        Log.i(TAG, "bundle ${sha.take(12)} ready (${dir.walkTopDown().count()} files)")
        return dir
    }

    private fun unzip(zip: File, dest: File) {
        val base = dest.canonicalFile
        ZipInputStream(zip.inputStream().buffered()).use { zin ->
            while (true) {
                val e = zin.nextEntry ?: break
                val out = File(base, e.name).canonicalFile
                require(out.path.startsWith(base.path + File.separator)) { "đường dẫn lạ trong gói: ${e.name}" }
                if (e.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    FileOutputStream(out).use { zin.copyTo(it) }
                }
            }
        }
    }

    private fun prune(root: File, keep: String) {
        val dirs = root.listFiles { f -> f.isDirectory && f.name.matches(Regex("[0-9a-f]{64}")) }?.toList() ?: return
        dirs.filter { it.name != keep }
            .sortedByDescending { it.lastModified() }
            .drop(KEEP_BUNDLES - 1)
            .forEach { it.deleteRecursively() }
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
