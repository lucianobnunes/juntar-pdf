package br.com.nucleodador.juntarpdf

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast

/**
 * Recebe fotos e PDFs compartilhados (de qualquer app), junta num PDF único
 * e abre na hora o menu "Enviar".
 */
class ShareActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val uris = extractUris(intent)
        if (uris.isEmpty()) {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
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
                val pdf = PdfMaker.build(this, uris)
                val hasUpdate = PdfMaker.latestVersion(timeoutMs = 1500)?.let { it > BuildConfig.VERSION_CODE } == true
                runOnUiThread {
                    if (hasUpdate) {
                        Toast.makeText(
                            applicationContext,
                            "Nova versão do Juntar em PDF disponível. Abra o app para atualizar.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    PdfMaker.share(this, pdf)
                    finish()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Não consegui gerar o PDF: ${e.message}", Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        }.start()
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
}
