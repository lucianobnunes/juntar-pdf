package br.com.nucleodador.juntarpdf

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Point
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.format.DateUtils
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Tela principal: lista as fotos e PDFs que chegaram pelo WhatsApp (lendo a pasta
 * do WhatsApp no celular), agrupados por horário de chegada. A pessoa marca os
 * arquivos do paciente e toca em "Gerar PDF". Nada sai do celular.
 */
class MainActivity : Activity() {

    private data class Item(
        val uri: Uri,
        val name: String,
        val mime: String,
        val time: Long,
        val isPdf: Boolean
    )

    private sealed class Row {
        data class Header(val group: List<Item>) : Row()
        data class File(val item: Item) : Row()
    }

    private val navy = Color.parseColor("#0F1D41")
    private val cyan = Color.parseColor("#03B3D8")
    private val muted = Color.parseColor("#5B6478")
    private val prefs by lazy { getSharedPreferences("config", MODE_PRIVATE) }
    private val selected = linkedSetOf<String>()
    private var rows = listOf<Row>()
    private var loading = false
    private val io = Executors.newSingleThreadExecutor()
    private val thumbs = Executors.newFixedThreadPool(2)
    private val thumbCache = LruCache<String, Bitmap>(120)

    private lateinit var listView: ListView
    private lateinit var generateButton: Button
    private lateinit var statusText: TextView
    private lateinit var updateBanner: TextView
    private val adapter = RowAdapter()

    private val dp get() = resources.displayMetrics.density
    private fun px(v: Int) = (v * dp).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Juntar em PDF"
        checkUpdate()
    }

    override fun onResume() {
        super.onResume()
        if (treeUri() == null) showSetup() else showList()
    }

    // ---------- Permissão da pasta do WhatsApp ----------

    private fun treeUri(): Uri? {
        val saved = prefs.getString("tree", null) ?: return null
        val uri = Uri.parse(saved)
        val ok = contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
        return if (ok) uri else null
    }

    private fun askFolder() {
        val initial = DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",
            "primary:Android/media/com.whatsapp/WhatsApp/Media"
        )
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            putExtra(DocumentsContract.EXTRA_INITIAL_URI, initial)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_FOLDER)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_FOLDER || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        prefs.edit().putString("tree", uri.toString()).apply()
    }

    private fun showSetup() {
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(24), px(32), px(24), px(24))
            addView(logo())
            addView(text("Primeiro acesso", 20f, navy, bold = true).apply { gravity = Gravity.CENTER_HORIZONTAL })
            addView(text(
                "Para mostrar os exames que chegaram no WhatsApp, o app precisa ler a pasta do WhatsApp neste celular.\n\n" +
                    "Na próxima tela, toque em \"Usar esta pasta\" e depois em \"Permitir\".\n\n" +
                    "Se a pasta não abrir sozinha, navegue até: Android › media › com.whatsapp › WhatsApp › Media.\n\n" +
                    "Os arquivos são só lidos, nunca enviados para a internet.",
                15f, navy
            ).apply { setPadding(0, px(16), 0, px(16)) })
            addView(primaryButton("Permitir acesso à pasta do WhatsApp") { askFolder() })
            addView(text(footer(), 12f, muted).apply { setPadding(0, px(24), 0, 0) })
        })
    }

    // ---------- Lista de arquivos ----------

    private fun showList() {
        listView = ListView(this).apply {
            adapter = this@MainActivity.adapter
            divider = null
            setOnItemClickListener { _, _, pos, _ -> onRowClick(rows[pos]) }
        }
        statusText = text("Procurando arquivos recebidos…", 13f, muted).apply {
            setPadding(px(16), px(8), px(16), px(4))
        }
        updateBanner = text("Nova versão disponível. Toque aqui para atualizar.", 14f, Color.WHITE, bold = true).apply {
            setBackgroundColor(cyan)
            setPadding(px(16), px(10), px(16), px(10))
            visibility = if (prefs.getBoolean("hasUpdate", false)) View.VISIBLE else View.GONE
            setOnClickListener { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(BuildConfig.UPDATE_URL))) }
        }
        generateButton = primaryButton("") { generate() }
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(8), px(16), px(12))
            setBackgroundColor(Color.WHITE)
            elevation = 8 * dp
            addView(generateButton)
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(linkButton("Limpar seleção") { selected.clear(); refreshUi() })
                addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))
                addView(linkButton("Trocar pasta") { askFolder() })
            })
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F4F6F9"))
            addView(updateBanner)
            addView(statusText)
            addView(listView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(bottom)
        })
        refreshUi()
        loadFiles()
    }

    private fun loadFiles() {
        val tree = treeUri() ?: return
        if (loading) return
        loading = true
        io.execute {
            val items = try { scan(tree) } catch (e: Exception) { null }
            runOnUiThread {
                loading = false
                if (items == null) {
                    statusText.text = "Não consegui ler a pasta. Toque em \"Trocar pasta\" e escolha a pasta Media do WhatsApp."
                    return@runOnUiThread
                }
                rows = buildRows(items)
                val present = items.map { it.uri.toString() }.toSet()
                selected.retainAll(present)
                statusText.text = if (items.isEmpty())
                    "Nenhuma foto ou PDF recebido nos últimos $DAYS dias. Confira se o arquivo foi baixado na conversa."
                else
                    "Recebidos nos últimos $DAYS dias. Toque num horário para marcar o grupo todo."
                refreshUi()
            }
        }
    }

    /** Percorre a pasta escolhida e pega fotos/PDFs de "WhatsApp Images" e "WhatsApp Documents". */
    private fun scan(tree: Uri): List<Item> {
        val since = System.currentTimeMillis() - DAYS * DateUtils.DAY_IN_MILLIS
        val result = mutableListOf<Item>()
        val rootId = DocumentsContract.getTreeDocumentId(tree)

        fun children(docId: String, action: (id: String, name: String, mime: String, modified: Long) -> Unit) {
            val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            contentResolver.query(
                uri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED
                ), null, null, null
            )?.use { c ->
                while (c.moveToNext()) {
                    action(c.getString(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getLong(3))
                }
            }
        }

        fun collect(folderId: String) {
            children(folderId) { id, name, mime, modified ->
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR || name.startsWith(".")) return@children
                if (modified < since) return@children
                val pdf = PdfMaker.isPdf(mime, name)
                if (pdf || PdfMaker.isImage(mime, name)) {
                    result += Item(DocumentsContract.buildDocumentUriUsingTree(tree, id), name, mime, modified, pdf)
                }
            }
        }

        fun walk(folderId: String, folderName: String, depth: Int) {
            val lower = folderName.lowercase(Locale.ROOT)
            val isTarget = lower.startsWith("whatsapp") && (lower.endsWith("images") || lower.endsWith("documents"))
            if (isTarget) { collect(folderId); return } // subpastas (Sent, Private) ficam de fora
            if (depth >= 4) return
            children(folderId) { id, name, mime, _ ->
                if (mime != DocumentsContract.Document.MIME_TYPE_DIR || name.startsWith(".")) return@children
                val n = name.lowercase(Locale.ROOT)
                val otherMedia = n.startsWith("whatsapp ") && !(n.endsWith("images") || n.endsWith("documents"))
                if (!otherMedia) walk(id, name, depth + 1)
            }
        }

        walk(rootId, rootId.substringAfterLast('/'), 0)
        return result.sortedByDescending { it.time }
    }

    /** Agrupa arquivos que chegaram em sequência (até 5 min de intervalo entre um e outro). */
    private fun buildRows(items: List<Item>): List<Row> {
        val out = mutableListOf<Row>()
        var group = mutableListOf<Item>()
        fun flush() {
            if (group.isEmpty()) return
            out += Row.Header(group.toList())
            group.forEach { out += Row.File(it) }
            group = mutableListOf()
        }
        for (item in items) {
            if (group.isNotEmpty() && group.last().time - item.time > GROUP_GAP_MS) flush()
            group += item
        }
        flush()
        return out
    }

    private fun onRowClick(row: Row) {
        when (row) {
            is Row.Header -> {
                val keys = row.group.map { it.uri.toString() }
                if (keys.all { it in selected }) selected.removeAll(keys.toSet()) else selected.addAll(keys)
            }
            is Row.File -> {
                val k = row.item.uri.toString()
                if (!selected.remove(k)) selected.add(k)
            }
        }
        refreshUi()
    }

    private fun refreshUi() {
        if (!::generateButton.isInitialized) return
        val n = selected.size
        generateButton.text = if (n == 0) "Marque os arquivos do paciente" else "Gerar PDF com $n arquivo(s)"
        generateButton.alpha = if (n == 0) 0.5f else 1f
        adapter.notifyDataSetChanged()
    }

    private fun generate() {
        if (selected.isEmpty()) {
            Toast.makeText(this, "Marque pelo menos um arquivo.", Toast.LENGTH_SHORT).show()
            return
        }
        // Ordem de chegada (mais antigo primeiro), como na conversa.
        val chosen = rows.filterIsInstance<Row.File>().map { it.item }
            .filter { it.uri.toString() in selected }
            .sortedBy { it.time }
            .map { it.uri }
        generateButton.isEnabled = false
        generateButton.text = "Gerando PDF…"
        io.execute {
            try {
                val pdf = PdfMaker.build(this, chosen)
                runOnUiThread {
                    selected.clear()
                    generateButton.isEnabled = true
                    refreshUi()
                    PdfMaker.share(this, pdf)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    generateButton.isEnabled = true
                    refreshUi()
                    Toast.makeText(this, "Não consegui gerar o PDF: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // ---------- Atualização ----------

    private fun checkUpdate() {
        Thread {
            val latest = PdfMaker.latestVersion(timeoutMs = 5000) ?: return@Thread
            val has = latest > BuildConfig.VERSION_CODE
            prefs.edit().putBoolean("hasUpdate", has).apply()
            runOnUiThread {
                if (::updateBanner.isInitialized) updateBanner.visibility = if (has) View.VISIBLE else View.GONE
            }
        }.start()
    }

    // ---------- Visual ----------

    private inner class RowAdapter : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getViewTypeCount() = 2
        override fun getItemViewType(position: Int) = if (rows[position] is Row.Header) 0 else 1

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View =
            when (val row = rows[position]) {
                is Row.Header -> headerView(row, convertView as? LinearLayout)
                is Row.File -> fileView(row.item, convertView as? LinearLayout)
            }
    }

    private val dayFmt = SimpleDateFormat("dd/MM", Locale("pt", "BR"))
    private val timeFmt = SimpleDateFormat("HH:mm", Locale("pt", "BR"))

    private fun whenLabel(t: Long): String {
        val day = when {
            DateUtils.isToday(t) -> "Hoje"
            DateUtils.isToday(t + DateUtils.DAY_IN_MILLIS) -> "Ontem"
            else -> dayFmt.format(Date(t))
        }
        return "$day, ${timeFmt.format(Date(t))}"
    }

    private fun headerView(row: Row.Header, reuse: LinearLayout?): View {
        val v = reuse ?: LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(16), px(18), px(16), px(6))
            addView(text("", 15f, navy, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(text("", 14f, cyan, bold = true))
        }
        val keys = row.group.map { it.uri.toString() }
        val all = keys.all { it in selected }
        val pdfs = row.group.count { it.isPdf }
        val photos = row.group.size - pdfs
        val parts = listOfNotNull(
            if (photos > 0) "$photos foto(s)" else null,
            if (pdfs > 0) "$pdfs PDF(s)" else null
        ).joinToString(" + ")
        (v.getChildAt(0) as TextView).text = "${whenLabel(row.group.first().time)} · $parts"
        (v.getChildAt(1) as TextView).text = if (all) "Desmarcar" else "Marcar todos"
        return v
    }

    private fun fileView(item: Item, reuse: LinearLayout?): View {
        val v = reuse ?: LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(16), px(6), px(12), px(6))
            setBackgroundColor(Color.WHITE)
            addView(ImageView(this@MainActivity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.parseColor("#E8ECF3"))
            }, LinearLayout.LayoutParams(px(52), px(52)))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(px(12), 0, px(8), 0)
                addView(text("", 14f, navy).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE })
                addView(text("", 12f, muted))
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(CheckBox(this@MainActivity).apply { isClickable = false; isFocusable = false })
        }
        val image = v.getChildAt(0) as ImageView
        val texts = v.getChildAt(1) as LinearLayout
        (texts.getChildAt(0) as TextView).text = item.name
        (texts.getChildAt(1) as TextView).text = (if (item.isPdf) "PDF · " else "Foto · ") + timeFmt.format(Date(item.time))
        (v.getChildAt(2) as CheckBox).isChecked = item.uri.toString() in selected
        loadThumb(image, item)
        return v
    }

    private fun loadThumb(view: ImageView, item: Item) {
        val key = item.uri.toString()
        view.tag = key
        thumbCache.get(key)?.let { view.setImageBitmap(it); return }
        view.setImageResource(if (item.isPdf) R.drawable.ic_pdf else android.R.color.transparent)
        if (item.isPdf) return
        thumbs.execute {
            val bmp = try {
                DocumentsContract.getDocumentThumbnail(contentResolver, item.uri, Point(px(104), px(104)), null)
            } catch (e: Exception) { null } ?: return@execute
            thumbCache.put(key, bmp)
            runOnUiThread { if (view.tag == key) view.setImageBitmap(bmp) }
        }
    }

    private fun logo() = ImageView(this).apply {
        setImageResource(R.drawable.ic_launcher_foreground)
        layoutParams = LinearLayout.LayoutParams(px(96), px(96)).apply { gravity = Gravity.CENTER_HORIZONTAL }
    }

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun primaryButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 16f
        setTextColor(Color.WHITE)
        setBackgroundColor(navy)
        setPadding(px(16), px(14), px(16), px(14))
        setOnClickListener { onClick() }
    }

    private fun linkButton(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 14f
        setTextColor(muted)
        setPadding(px(4), px(10), px(4), px(4))
        setOnClickListener { onClick() }
    }

    private fun footer() = "Versão ${BuildConfig.VERSION_NAME} · nunes app"

    companion object {
        private const val REQ_FOLDER = 10
        private const val DAYS = 7
        private const val GROUP_GAP_MS = 5 * 60 * 1000L
    }
}
