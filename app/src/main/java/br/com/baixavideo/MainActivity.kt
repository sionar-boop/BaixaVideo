package br.com.baixavideo

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var link: EditText
    private lateinit var qualidade: RadioGroup

    override fun onCreate(estadoSalvo: Bundle?) {
        super.onCreate(estadoSalvo)
        setContentView(R.layout.tela)
        link = findViewById(R.id.link)
        qualidade = findViewById(R.id.qualidade)

        findViewById<Button>(R.id.colar).setOnClickListener { colar() }
        findViewById<Button>(R.id.baixar).setOnClickListener { baixar() }
        findViewById<Button>(R.id.escolher_capa).setOnClickListener { escolherCapa() }
        findViewById<Button>(R.id.tirar_capa).setOnClickListener {
            Baixador.arquivoCapa(this).delete()
            mostrarCapa()
        }
        findViewById<Button>(R.id.abrir).setOnClickListener {
            val e = Estado.atual
            lancar(Intent(Intent.ACTION_VIEW).setDataAndType(e.arquivo, e.tipo))
        }
        findViewById<Button>(R.id.compartilhar).setOnClickListener {
            val e = Estado.atual
            lancar(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(e.tipo).putExtra(Intent.EXTRA_STREAM, e.arquivo), null))
        }
        mostrarCapa()
        if (estadoSalvo == null) receber(intent)
    }

    override fun onNewIntent(novo: Intent) {
        super.onNewIntent(novo)
        receber(novo)
    }

    override fun onStart() {
        super.onStart()
        Estado.aoMudar = ::mostrar
        mostrar(Estado.atual)
    }

    override fun onStop() {
        Estado.aoMudar = null
        super.onStop()
    }

    /** Link que chegou pelo botão Compartilhar de outro app. */
    private fun receber(i: Intent) {
        if (i.action != Intent.ACTION_SEND) return
        val achado = acharLink(i.getStringExtra(Intent.EXTRA_TEXT))
        if (achado != null) link.setText(achado) else avisar("Não veio nenhum link.")
    }

    private fun colar() {
        val area = getSystemService(ClipboardManager::class.java)
        val achado = acharLink(area.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString())
        if (achado != null) link.setText(achado) else avisar("Copie o link do vídeo primeiro.")
    }

    private fun acharLink(texto: String?) = Regex("https?://\\S+").find(texto.orEmpty())?.value

    private fun baixar() {
        val url = acharLink(link.text.toString())
        if (url == null) {
            avisar("Cole um link completo, começando com https://")
            return
        }
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(link.windowToken, 0)
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        val q = when (qualidade.checkedRadioButtonId) {
            R.id.q_1080 -> "1080"
            R.id.q_720 -> "720"
            R.id.q_480 -> "480"
            R.id.q_mp3 -> "mp3"
            else -> "melhor"
        }
        Estado.atual = Estado("Procurando o vídeo…", ocupado = true)
        thread {
            try {
                val achados = Baixador(applicationContext).procurar(url)
                runOnUiThread {
                    if (isFinishing || isDestroyed) {
                        Estado.atual = Estado()
                    } else if (achados.size == 1) {
                        pedirNome(url, achados[0], q)
                    } else {
                        escolherVideos(url, achados, q)
                    }
                }
            } catch (e: Throwable) {
                runOnUiThread { Estado.atual = Estado(Baixador.explicarErro(e), erro = true) }
            }
        }
    }

    private fun escolherVideos(url: String, achados: List<Achado>, q: String) {
        val nomes = achados.map { a ->
            val tempo = if (a.segundos > 0) " (%d:%02d)".format(a.segundos / 60, a.segundos % 60) else ""
            "${a.posicao}. ${a.titulo}$tempo"
        }
        val marcados = BooleanArray(achados.size)
        AlertDialog.Builder(this)
            .setTitle("Quais vídeos baixar?")
            .setMultiChoiceItems(nomes.toTypedArray(), marcados) { _, i, sim -> marcados[i] = sim }
            .setPositiveButton("Continuar") { _, _ ->
                val escolhidos = achados.filterIndexed { i, _ -> marcados[i] }
                when (escolhidos.size) {
                    0 -> {
                        Estado.atual = Estado()
                        avisar("Marque pelo menos um vídeo.")
                    }
                    1 -> pedirNome(url, escolhidos[0], q)
                    else -> comecar(url, escolhidos.map { it.posicao }, "", q)
                }
            }
            .setNegativeButton("Cancelar") { d, _ -> d.cancel() }
            .setOnCancelListener { Estado.atual = Estado() }
            .show()
    }

    private fun pedirNome(url: String, achado: Achado, q: String) {
        val campo = EditText(this).apply {
            setText(Baixador.limparNome(achado.titulo))
            setSingleLine()
            setSelectAllOnFocus(true)
            contentDescription = "Nome do arquivo"
        }
        val margem = (20 * resources.displayMetrics.density).toInt()
        val caixa = FrameLayout(this).apply {
            setPadding(margem, margem / 2, margem, 0)
            addView(campo)
        }
        AlertDialog.Builder(this)
            .setTitle("Nome do arquivo")
            .setView(caixa)
            .setPositiveButton("Baixar") { _, _ ->
                comecar(url, listOf(achado.posicao), Baixador.limparNome(campo.text.toString()), q)
            }
            .setNegativeButton("Cancelar") { d, _ -> d.cancel() }
            .setOnCancelListener { Estado.atual = Estado() }
            .show()
    }

    private fun comecar(url: String, posicoes: List<Int>, nome: String, q: String) {
        Estado.atual = Estado("Preparando…", ocupado = true)
        startForegroundService(
            Intent(this, BaixarService::class.java)
                .putExtra("url", url)
                .putExtra("posicoes", posicoes.toIntArray())
                .putExtra("nome", nome)
                .putExtra("qualidade", q)
                .putExtra("borrar", findViewById<CheckBox>(R.id.borrar).isChecked),
        )
    }

    private fun mostrar(e: Estado) {
        findViewById<Button>(R.id.baixar).isEnabled = !e.ocupado
        findViewById<TextView>(R.id.mensagem).apply {
            text = e.mensagem
            setTextColor(getColor(if (e.erro) R.color.erro else R.color.texto))
            visibility = visivel(e.mensagem.isNotEmpty())
        }
        findViewById<ProgressBar>(R.id.barra).apply {
            visibility = visivel(e.ocupado)
            isIndeterminate = e.progresso < 0
            if (e.progresso >= 0) progress = e.progresso
        }
        findViewById<View>(R.id.acoes).visibility = visivel(e.arquivo != null)
    }

    private fun escolherCapa() {
        val i = Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE)
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(i, 1)
        } catch (e: ActivityNotFoundException) {
            avisar("Não achei um app de fotos.")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(pedido: Int, resultado: Int, dados: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(pedido, resultado, dados)
        val uri = dados?.data
        if (pedido == 1 && resultado == RESULT_OK && uri != null) thread { salvarCapa(uri) }
    }

    private fun salvarCapa(uri: Uri) {
        val ok = try {
            val foto = ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, info, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val k = minOf(1f, 1280f / maxOf(info.size.width, info.size.height))
                d.setTargetSize(maxOf(1, (info.size.width * k).toInt()), maxOf(1, (info.size.height * k).toInt()))
            }
            Baixador.arquivoCapa(this).outputStream().use { foto.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        } catch (e: Exception) {
            false
        }
        runOnUiThread {
            mostrarCapa()
            if (!ok) avisar("Não consegui abrir essa imagem.")
        }
    }

    private fun mostrarCapa() {
        val arq = Baixador.arquivoCapa(this)
        val tem = arq.isFile
        findViewById<ImageView>(R.id.capa).apply {
            visibility = visivel(tem)
            setImageBitmap(if (tem) BitmapFactory.decodeFile(arq.path) else null)
        }
        findViewById<View>(R.id.tirar_capa).visibility = visivel(tem)
        findViewById<Button>(R.id.escolher_capa).text = if (tem) "Trocar" else "Escolher imagem"
    }

    private fun lancar(i: Intent) {
        try {
            startActivity(i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: ActivityNotFoundException) {
            avisar("Não achei um app para abrir o arquivo.")
        }
    }

    private fun visivel(sim: Boolean) = if (sim) View.VISIBLE else View.GONE

    private fun avisar(texto: String) = Toast.makeText(this, texto, Toast.LENGTH_LONG).show()
}
