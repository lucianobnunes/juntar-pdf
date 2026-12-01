package br.com.nucleodador.juntarpdf

import android.app.Activity
import android.content.ClipData
import android.content.Context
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
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Junta fotos e PDFs num PDF único — um arquivo por página, na ordem recebida. Tudo no celular. */
object PdfMaker {

    private const val A4_W = 595   // A4 em pontos (1/72 pol.)
    private const val A4_H = 842
    private const val MARGIN = 18
    private const val MAX_IMAGE_SIDE = 2000 // limita resolução para o PDF não ficar gigante
    private val imageExt = Regex(".*\\.(jpe?g|png|webp|heic|heif|gif|bmp)$", RegexOption.IGNORE_CASE)

    fun isPdf(type: String?, name: String) = type == "application/pdf" || name.endsWith(".pdf", true)
    fun isImage(type: String?, name: String) = (type?.startsWith("image/") == true) || imageExt.matches(name)

    fun build(ctx: Context, uris: List<Uri>): File {
        val doc = PdfDocument()
        var pages = 0
        val skipped = mutableListOf<String>()

        for (uri in uris) {
            val type = ctx.contentResolver.getType(uri)
            val name = displayName(ctx, uri)
            try {
                pages = when {
                    isPdf(type, name) -> addPdf(ctx, doc, uri, pages)
                    isImage(type, name) -> addImage(ctx, doc, uri, pages)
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

        val dir = File(ctx.cacheDir, "pdfs").apply {
            mkdirs()
            listFiles()?.forEach { it.delete() } // apaga PDFs antigos (dados de pacientes)
        }
        val stamp = SimpleDateFormat("dd-MM-yyyy_HH'h'mm", Locale("pt", "BR")).format(Date())
        val out = File(dir, "Exames_$stamp.pdf")
        FileOutputStream(out).use { doc.writeTo(it) }
        doc.close()
        return out
    }

    /** Abre o menu "Enviar" do Android com o PDF pronto. */
    fun share(activity: Activity, file: File) {
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        activity.startActivity(Intent.createChooser(send, "Enviar PDF"))
    }

    /** Lê o número da última versão publicada (version.json da página de download). */
    fun latestVersion(timeoutMs: Int): Int? = try {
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

    private fun addImage(ctx: Context, doc: PdfDocument, uri: Uri, count: Int): Int {
        val source = ImageDecoder.createSource(ctx.contentResolver, uri)
        // ImageDecoder já corrige a rotação (EXIF) das fotos.
        val bmp = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val w = info.size.width
            val h = info.size.height
            val s = MAX_IMAGE_SIDE.toFloat() / maxOf(w, h)
            if (s < 1f) decoder.setTargetSize((w * s).toInt(), (h * s).toInt())
        }
        val landscape = bmp.width > bmp.height
        val pw = if (landscape) A4_H else A4_W
        val ph = if (landscape) A4_W else A4_H

        val page = doc.startPage(PdfDocument.PageInfo.Builder(pw, ph, count + 1).create())
        val s = minOf((pw - 2 * MARGIN).toFloat() / bmp.width, (ph - 2 * MARGIN).toFloat() / bmp.height)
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

    private fun addPdf(ctx: Context, doc: PdfDocument, uri: Uri, count: Int): Int {
        var n = count
        val tmp = File(ctx.cacheDir, "entrada.pdf")
        ctx.contentResolver.openInputStream(uri)!!.use { input ->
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
        val page = doc.startPage(PdfDocument.PageInfo.Builder(A4_W, A4_H, count + 1).create())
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

    private fun displayName(ctx: Context, uri: Uri): String {
        try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) return c.getString(0) ?: ""
            }
        } catch (_: Exception) { }
        return uri.lastPathSegment ?: ""
    }
}
