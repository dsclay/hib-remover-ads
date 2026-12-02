package com.dex.adfree.ai

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** "Summarise this page": downloads a small model once, then runs it on the phone. */
class Summarizer(private val context: Context) {
    enum class Phase { NEED_MODEL, DOWNLOADING, LOADING, WORKING, DONE, ERROR }

    var open by mutableStateOf(false)
    var phase by mutableStateOf(Phase.NEED_MODEL)
    var text by mutableStateOf("")
    var message by mutableStateOf("")
    var progress by mutableFloatStateOf(0f)
    var downloadedMb by mutableStateOf(0)

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var stopped = false
    private var title = ""
    private var pageText = ""

    private val modelFile get() = File(context.filesDir, "models/$MODEL_FILE")
    val hasModel: Boolean get() = modelFile.exists()

    fun start(pageTitle: String, content: String) {
        if (content.length < 150) {
            fail("There isn't enough text on this page to summarise.")
            open = true
            return
        }
        title = pageTitle
        pageText = content
        text = ""
        open = true
        if (hasModel) run() else phase = Phase.NEED_MODEL
    }

    fun download() {
        stopped = false
        phase = Phase.DOWNLOADING
        progress = 0f
        downloadedMb = 0
        worker.execute {
            try {
                fetchModel()
                if (stopped) post { close() } else { post { run() } }
            } catch (e: Exception) {
                if (!stopped) post { fail("Download failed: ${e.message?.take(80) ?: "no connection"}") }
            }
        }
    }

    private fun fetchModel() {
        val dir = modelFile.parentFile!!
        dir.mkdirs()
        val part = File(dir, "$MODEL_FILE.part")
        val have = if (part.exists()) part.length() else 0L
        val c = URL(MODEL_URL).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 30000
        if (have > 0) c.setRequestProperty("Range", "bytes=$have-")
        val code = c.responseCode
        if (code != 200 && code != 206) throw IOException("Server said $code")
        val resumed = code == 206
        val start = if (resumed) have else 0L
        val total = start + c.contentLengthLong
        FileOutputStream(part, resumed).use { out ->
            c.inputStream.use { input ->
                val buf = ByteArray(65536)
                var done = start
                var lastUi = 0L
                while (!stopped) {
                    val r = input.read(buf)
                    if (r < 0) break
                    out.write(buf, 0, r)
                    done += r
                    val now = System.currentTimeMillis()
                    if (now - lastUi > 300) {
                        lastUi = now
                        post { progress = if (total > 0) done.toFloat() / total else 0f; downloadedMb = (done / 1_000_000).toInt() }
                    }
                }
                if (stopped) return
                if (c.contentLengthLong > 0 && done < total) throw IOException("Connection dropped, try again to resume")
            }
        }
        if (!part.renameTo(modelFile)) throw IOException("Can't save the model")
    }

    private fun run() {
        stopped = false
        phase = Phase.LOADING
        text = ""
        worker.execute {
            val bad = Llm.prepare(context) ?: Llm.load(modelFile.absolutePath, CONTEXT)
            if (bad != null) {
                // A broken download would fail every time: remove it so the next try starts fresh.
                if (bad.startsWith("Can't read")) modelFile.delete()
                post { fail(bad) }
                return@execute
            }
            if (stopped) { Llm.unload(); post { close() }; return@execute }
            post { phase = Phase.WORKING }
            val user = "Title: $title\n\n$pageText"
            val err = Llm.generate(SYSTEM, user, 320, 0.2f, object : PieceCallback {
                override fun onPiece(piece: String): Boolean {
                    post { text += piece }
                    return !stopped
                }
            })
            Llm.unload()
            post {
                if (err != null) fail(err) else if (open) phase = Phase.DONE
            }
        }
    }

    /** Stops whatever is running (download or writing). */
    fun stop() {
        stopped = true
        Llm.cancel()
        if (phase == Phase.DOWNLOADING || phase == Phase.LOADING) close()
        else if (phase == Phase.WORKING) phase = Phase.DONE
    }

    fun close() {
        stopped = true
        Llm.cancel()
        open = false
    }

    fun deleteModel() {
        modelFile.delete()
        File(modelFile.parentFile, "$MODEL_FILE.part").delete()
        close()
    }

    private fun fail(msg: String) {
        message = msg
        phase = Phase.ERROR
    }

    private fun post(f: () -> Unit) { main.post(f) }

    companion object {
        const val MODEL_FILE = "EchoSwift-700M.i1-Q4_K_M.gguf"
        const val MODEL_MB = 469
        private const val MODEL_URL = "https://huggingface.co/mradermacher/EchoSwift-700M-i1-GGUF/resolve/main/$MODEL_FILE"
        private const val CONTEXT = 4096
        private const val SYSTEM =
            "You summarise web pages. Reply with 4 to 6 short bullet points (each starting with \"- \") covering the main " +
                "points. Use only the information in the page text. Do not add an introduction or a conclusion."
    }
}
