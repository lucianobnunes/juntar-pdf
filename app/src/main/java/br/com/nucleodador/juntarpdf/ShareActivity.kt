package br.com.nucleodador.juntarpdf

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Recebe fotos e PDFs compartilhados (ex.: do WhatsApp), junta tudo num PDF único
 * — um arquivo por página, na ordem em que vieram — e abre na hora o menu
 * "Compartilhar" para enviar o PDF de volta. Tudo é feito no próprio celular.
 */
class ShareActivity : Activity() {

    private val a4W = 595   // A4 em pontos (1/72 pol.)
    private val a4H = 842
    private val margin = 18
    private val maxImageSide = 2000 // limita resolução para o PDF não ficar gigante

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val uris = extractUris(intent)
        if (uris.isEmpty()) {
            showHomeScreen()
            return
        }

        setFinishOnTouchOutside(false)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(64, 64, 64, 64)
            addView(ProgressBar(this@ShareActivity))
            addView(TextView(this@ShareActivity).apply {
                text = "Juntando ${uris.size} arquivo(s) em um PDF…"
                textSize = 16f
                setPadding(0, 32, 0, 0)
            })
        })

        Thread {
            try {
                val pdf = buildPdf(uris)
                val hasUpdate = latestVersion(timeoutMs = 1500)?.let { it > BuildConfig.VERSION_CODE } == true
                runOnUiThread {
                    if (hasUpdate) {
                        Toast.makeText(
                            applicationContext,
                            "Nova versão do Juntar em PDF disponível. Abra o app para atualizar.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    sharePdf(pdf)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Não consegui gerar o PDF: ${e.message}", Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        }.start()
    }

    /** Tela ao tocar no ícone: explica o uso e verifica atualização. */
    private fun showHomeScreen() {
        val status = TextView(this).apply {
            text = "Verificando atualizações…"
            textSize = 14f
            setPadding(0, 32, 0, 0)
        }
        val updateButton = Button(this).apply {
            text = "Atualizar agora"
            visibility = View.GONE
            setOnClickListener {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(BuildConfig.UPDATE_URL)))
                finish()
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 48, 64, 48)
            val logoSize = (88 * resources.displayMetrics.density).toInt()
            addView(ImageView(this@ShareActivity).apply {
                setImageResource(R.drawable.ic_launcher_foreground)
                layoutParams = LinearLayout.LayoutParams(logoSize, logoSize).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                }
            })
            addView(TextView(this@ShareActivity).apply {
                text = "Juntar em PDF"
                textSize = 20f
                gravity = Gravity.CENTER_HORIZONTAL
            })
            addView(TextView(this@ShareActivity).apply {
                text = "No WhatsApp, selecione as fotos e PDFs, toque em Compartilhar e escolha \"Juntar em PDF\"."
                textSize = 15f
                setPadding(0, 24, 0, 0)
            })
            addView(status)
            addView(updateButton)
            addView(TextView(this@ShareActivity).apply {
                text = "Versão ${BuildConfig.VERSION_NAME} · nunes app"
                textSize = 12f
                setPadding(0, 32, 0, 0)
            })
        })

        Thread {
            val latest = latestVersion(timeoutMs = 5000)
            runOnUiThread {
                when {
                    latest == null -> status.text = "Não foi possível verificar atualizações agora."
                    latest > BuildConfig.VERSION_CODE -> {
                        status.text = "Nova versão disponível."
                        updateButton.visibility = View.VISIBLE
                    }
                    else -> status.text = "Você está na versão mais recente."
                }
            }
        }.start()
    }

    /** Lê o número da última versão publicada em pdf.nunesapp.com.br/version.json. */
    private fun latestVersion(timeoutMs: Int): Int? = try {
        val conn = URL(BuildConfig.UPDATE_URL + "version.json").openConnection() as HttpURLConnection
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.useCaches = false
        val body = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()
        JSONObject(body).getInt("versionCode")
    } catch (e: Exception) {
        null
    }

    @Suppress("DEPRECATION")
    private fun extractUris(intent: Intent?): List<Uri> {
        val list = mutableListOf<Uri>()
        when (intent?.action) {
            Intent.ACTION_SEND ->
                (intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let { list += it }
            Intent.ACTION_SEND_MULTIPLE ->
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { list += it }
        }
        if (list.isEmpty()) {
            intent?.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { list += it }
            }
        }
        return list
    }

    private fun buildPdf(uris: List<Uri>): File {
        val doc = PdfDocument()
        var pages = 0
        val skipped = mutableListOf<String>()
        val imageExt = Regex(".*\\.(jpe?g|png|webp|heic|heif|gif|bmp)$", RegexOption.IGNORE_CASE)

        for (uri in uris) {
            val type = contentResolver.getType(uri) ?: ""
            val name = displayName(uri)
            try {
                pages = when {
                    type == "application/pdf" || name.endsWith(".pdf", true) -> addPdf(doc, uri, pages)
                    type.startsWith("image/") || imageExt.matches(name) -> addImage(doc, uri, pages)
                    else -> { skipped += name; pages }
                }
            } catch (e: Exception) {
                skipped += name
            }
        }

        if (pages == 0) {
            doc.close()
            throw Exception("nenhuma foto ou PDF compatível foi recebido")
        }
        if (skipped.isNotEmpty()) pages = addSkippedPage(doc, skipped, pages)

        val dir = File(cacheDir, "pdfs").apply {
            mkdirs()
            listFiles()?.forEach { it.delete() } // apaga PDFs antigos (dados de pacientes)
        }
        val stamp = SimpleDateFormat("dd-MM-yyyy_HH'h'mm", Locale("pt", "BR")).format(Date())
        val out = File(dir, "Exames_$stamp.pdf")
        FileOutputStream(out).use { doc.writeTo(it) }
        doc.close()
        return out
    }

    private fun addImage(doc: PdfDocument, uri: Uri, count: Int): Int {
        val source = ImageDecoder.createSource(contentResolver, uri)
        // ImageDecoder já corrige a rotação (EXIF) das fotos.
        val bmp = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val w = info.size.width
            val h = info.size.height
            val s = maxImageSide.toFloat() / maxOf(w, h)
            if (s < 1f) decoder.setTargetSize((w * s).toInt(), (h * s).toInt())
        }
        val landscape = bmp.width > bmp.height
        val pw = if (landscape) a4H else a4W
        val ph = if (landscape) a4W else a4H

        val page = doc.startPage(PdfDocument.PageInfo.Builder(pw, ph, count + 1).create())
        val availW = (pw - 2 * margin).toFloat()
        val availH = (ph - 2 * margin).toFloat()
        val s = minOf(availW / bmp.width, availH / bmp.height)
        val dw = bmp.width * s
        val dh = bmp.height * s
        val left = (pw - dw) / 2
        val top = (ph - dh) / 2
        page.canvas.drawColor(Color.WHITE)
        page.canvas.drawBitmap(bmp, null, RectF(left, top, left + dw, top + dh), Paint(Paint.FILTER_BITMAP_FLAG))
        doc.finishPage(page)
        bmp.recycle()
        return count + 1
    }

    private fun addPdf(doc: PdfDocument, uri: Uri, count: Int): Int {
        var n = count
        val tmp = File(cacheDir, "entrada.pdf")
        contentResolver.openInputStream(uri)!!.use { input ->
            tmp.outputStream().use { input.copyTo(it) }
        }
        try {
            ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    for (i in 0 until renderer.pageCount) {
                        renderer.openPage(i).use { p ->
                            val scale = 2f // ~144 dpi, legível e leve
                            val bmp = Bitmap.createBitmap(
                                (p.width * scale).toInt(), (p.height * scale).toInt(), Bitmap.Config.ARGB_8888
                            )
                            bmp.eraseColor(Color.WHITE)
                            p.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

                            n++
                            val page = doc.startPage(PdfDocument.PageInfo.Builder(p.width, p.height, n).create())
                            page.canvas.drawBitmap(bmp, null, Rect(0, 0, p.width, p.height), Paint(Paint.FILTER_BITMAP_FLAG))
                            doc.finishPage(page)
                            bmp.recycle()
                        }
                    }
                }
            }
        } finally {
            tmp.delete()
        }
        return n
    }

    private fun addSkippedPage(doc: PdfDocument, names: List<String>, count: Int): Int {
        val page = doc.startPage(PdfDocument.PageInfo.Builder(a4W, a4H, count + 1).create())
        val paint = Paint().apply { textSize = 13f; isAntiAlias = true }
        var y = 60f
        page.canvas.drawText("Arquivos que não puderam ser incluídos:", 40f, y, paint)
        for (name in names) {
            y += 22f
            page.canvas.drawText("• $name", 50f, y, paint)
        }
        doc.finishPage(page)
        return count + 1
    }

    private fun displayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getString(0) ?: ""
        }
        return uri.lastPathSegment ?: ""
    }

    private fun sharePdf(file: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, "Enviar PDF"))
        finish()
    }
}
