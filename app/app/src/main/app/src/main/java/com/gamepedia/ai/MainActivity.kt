package com.gamepedia.ai

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.StatFs
import android.provider.OpenableColumns
import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.google.ai.edge.litertlm.*
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {
    private lateinit var web: WebView
    private val io = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    private var engine: Engine? = null
    private var conv: Conversation? = null
    private var modelFile: File? = null
    private val systemPrompt = "Sos GAMEPEDIA AI, un asistente en español sobre videojuegos y pesca. Respondé de forma clara y útil. No inventes datos; si no sabés algo, decilo."

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(this, "Android")
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")
    }

    private fun js(code: String) = runOnUiThread { web.evaluateJavascript(code, null) }
    private fun status(msg: String) = js("window.onGemmaStatus && window.onGemmaStatus(${JSONObject.quote(msg)})")

    @JavascriptInterface
    fun chooseModel() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(i, 10)
    }

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req != 10 || res != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        io.execute {
            try {
                closeModel()
                val dir = File(filesDir, "models").apply { mkdirs() }
                dir.listFiles()?.forEach { it.delete() }
                var name = "modelo.litertlm"
                var size = -1L
                contentResolver.query(uri, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val si = c.getColumnIndex(OpenableColumns.SIZE)
                        if (ni >= 0) name = c.getString(ni) ?: name
                        if (si >= 0) size = c.getLong(si)
                    }
                }
                val free = StatFs(filesDir.path).availableBytes
                if (size > 0 && free < size + 200_000_000L) {
                    status("Espacio insuficiente para copiar $name")
                    return@execute
                }
                status("Copiando $name...")
                val dst = File(dir, name)
                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(dst).use { out ->
                        val buf = ByteArray(1024 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                    }
                } ?: throw IllegalStateException("No se pudo abrir el archivo seleccionado.")
                modelFile = dst
                status("Modelo copiado: $name")
            } catch (e: Exception) {
                status("No se pudo instalar el modelo: ${e.message}")
            }
        }
    }

    @JavascriptInterface
    fun loadModel(useGpu: Boolean) {
        val f = modelFile ?: File(filesDir, "models").listFiles()?.firstOrNull()
        if (f == null || !f.exists()) {
            status("Primero seleccioná tu archivo .litertlm.")
            return
        }
        io.execute {
            try {
                closeModel()
                status("Cargando ${f.name}...")
                val created = try {
                    val b = if (useGpu) Backend.GPU() else Backend.CPU()
                    Engine(EngineConfig(modelPath = f.absolutePath, backend = b)).also { it.initialize() }
                } catch (e: Exception) {
                    if (!useGpu) throw e
                    status("GPU falló, reintentando en CPU...")
                    Engine(EngineConfig(modelPath = f.absolutePath, backend = Backend.CPU())).also { it.initialize() }
                }
                engine = created
                conv = created.createConversation(ConversationConfig(systemInstruction = Contents.of(systemPrompt)))
                status("Modelo listo: ${f.name}")
            } catch (e: Exception) {
                status("No se pudo cargar el modelo: ${e.message}")
            }
        }
    }

    @JavascriptInterface
    fun askGemma(prompt: String) {
        val c = conv ?: return status("Primero cargá un modelo.")
        if (!busy.compareAndSet(false, true)) return status("Esperá a que termine la respuesta actual.")
        io.execute {
            try {
                val reply = c.sendMessage(prompt).toString()
                js("window.onGemmaResponse && window.onGemmaResponse(${JSONObject.quote(reply)})")
            } catch (e: Exception) {
                status("Error de Gemma: ${e.message}")
            } finally {
                busy.set(false)
            }
        }
    }

    @JavascriptInterface
    fun saveWebInfo(urlStr: String) {
        if (!urlStr.startsWith("http://") && !urlStr.startsWith("https://")) {
            js("document.getElementById('offlinestatus').textContent='El enlace debe comenzar con http:// o https://.'")
            return
        }
        io.execute {
            try {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    setRequestProperty("User-Agent", "GAMEPEDIA-AI/3.0 (lector offline)")
                    connectTimeout = 10000
                    readTimeout = 10000
                }
                val bytes = conn.inputStream.use { it.readNBytes(2 * 1024 * 1024 + 1) }
                if (bytes.size > 2 * 1024 * 1024) throw IllegalStateException("La página supera el límite de 2 MB.")
                val clean = String(bytes).replace(Regex("(?is)<(script|style)[^>]*>.*?</\\1>"), " ")
                    .replace(Regex("(?s)<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
                File(filesDir, "offline.txt").writeText(clean)
                js("document.getElementById('offlinestatus').textContent='Artículo guardado (${clean.length} caracteres).'")
                js("window.onOfflineSaved && window.onOfflineSaved(${JSONObject.quote(clean.take(4000))})")
            } catch (e: Exception) {
                js("document.getElementById('offlinestatus').textContent=${JSONObject.quote("Error: " + e.message)}")
            }
        }
    }

    private fun closeModel() {
        runCatching { conv?.close() }; conv = null
        runCatching { engine?.close() }; engine = null
    }

    override fun onDestroy() {
        closeModel()
        io.shutdownNow()
        super.onDestroy()
    }
}
