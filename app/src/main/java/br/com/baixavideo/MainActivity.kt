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
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private lateinit var link: EditText

    /** Os formatos ficam em duas linhas, então a escolha única é feita aqui e não por um RadioGroup. */
    private val formatos = mapOf(
        R.id.q_melhor to "melhor",
        R.id.q_1080 to "1080",
        R.id.q_720 to "720",
        R.id.q_480 to "480",
        R.id.q_mp3 to "mp3",
        R.id.q_imagem to "imagem",
    )

    override fun onCreate(estadoSalvo: Bundle?) {
        super.onCreate(estadoSalvo)
        setContentView(R.layout.tela)
        link = findViewById(R.id.link)
        for (id in formatos.keys) {
            findViewById<View>(id).setOnClickListener {
                for (outro in formatos.keys) findViewById<RadioButton>(outro).isChecked = outro == id
                ajustarBorrar()
            }
        }
        findViewById<Button>(R.id.converter).setOnClickListener { escolher("video/*", 3) }

        findViewById<Button>(R.id.colar).setOnClickListener { colar() }
        findViewById<Button>(R.id.baixar).setOnClickListener { baixar() }
        findViewById<Button>(R.id.escolher_capa).setOnClickListener { escolher("image/*", 1) }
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
        ajustarBorrar()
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
        val q = formato()
        Estado.atual = Estado(if (q == "imagem") "Procurando a imagem…" else "Procurando o vídeo…", ocupado = true)
        thread {
            try {
                val achados = Baixador(applicationContext).procurar(url, q)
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

    private fun formato() = formatos.entries.first { findViewById<RadioButton>(it.key).isChecked }.value

    /** Borrar rostos só vale para vídeo. */
    private fun ajustarBorrar() {
        findViewById<CheckBox>(R.id.borrar).isEnabled = formato() !in listOf("mp3", "imagem")
    }

    private fun escolherVideos(url: String, achados: List<Achado>, q: String) {
        val marcados = BooleanArray(achados.size)
        val fotos = Miniaturas(applicationContext)
        val lista = ListView(this)
        val linhas = object : BaseAdapter() {
            override fun getCount() = achados.size
            override fun getItem(i: Int) = achados[i]
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(i: Int, antiga: View?, pai: ViewGroup): View {
                val linha = antiga ?: layoutInflater.inflate(R.layout.item_video, pai, false)
                val a = achados[i]
                val tempo = if (a.segundos > 0) "\n%d:%02d".format(a.segundos / 60, a.segundos % 60) else ""
                linha.findViewById<TextView>(R.id.item_titulo).text = "${a.posicao}. ${a.titulo}$tempo"
                linha.findViewById<CheckBox>(R.id.item_marca).isChecked = marcados[i]
                fotos.mostrar(a, linha.findViewById(R.id.item_foto)) { notifyDataSetChanged() }
                return linha
            }
        }
        lista.adapter = linhas
        lista.setOnItemClickListener { _, _, i, _ ->
            marcados[i] = !marcados[i]
            linhas.notifyDataSetChanged()
        }
        AlertDialog.Builder(this)
            .setTitle(if (q == "imagem") "Quais imagens baixar?" else "Quais vídeos baixar?")
            .setView(lista)
            .setOnDismissListener { fotos.fechar() }
            .setPositiveButton("Continuar") { _, _ ->
                val escolhidos = achados.filterIndexed { i, _ -> marcados[i] }
                when (escolhidos.size) {
                    0 -> {
                        Estado.atual = Estado()
                        avisar("Marque pelo menos um.")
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
        val fotos = Miniaturas(applicationContext)
        val foto = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        fun mostrarFoto() = fotos.mostrar(achado, foto) { fotos.mostrar(achado, foto) {} }
        mostrarFoto()
        dialogoNome(achado.titulo, "Baixar", foto, { fotos.fechar() }) { nome ->
            comecar(url, listOf(achado.posicao), nome, q, achado.imagem)
        }
    }

    private fun dialogoNome(titulo: String, botao: String, foto: ImageView?, aoFechar: () -> Unit, aoConfirmar: (String) -> Unit) {
        val campo = EditText(this).apply {
            setText(Baixador.limparNome(titulo))
            setSingleLine()
            setSelectAllOnFocus(true)
            contentDescription = "Nome do arquivo"
        }
        val dp = resources.displayMetrics.density
        val margem = (20 * dp).toInt()
        val caixa = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(margem, margem / 2, margem, 0)
            if (foto != null) addView(foto, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (170 * dp).toInt()))
            addView(campo)
        }
        AlertDialog.Builder(this)
            .setTitle("Nome do arquivo")
            .setView(caixa)
            .setPositiveButton(botao) { _, _ -> aoConfirmar(Baixador.limparNome(campo.text.toString())) }
            .setNegativeButton("Cancelar") { d, _ -> d.cancel() }
            .setOnCancelListener { Estado.atual = Estado() }
            .setOnDismissListener { aoFechar() }
            .show()
    }

    private fun converter(video: Uri) {
        if (Estado.atual.ocupado) {
            avisar("Espere terminar o que está em andamento.")
            return
        }
        dialogoNome(Baixador(applicationContext).nomeDe(video), "Converter", null, {}) { nome ->
            Estado.atual = Estado("Preparando…", ocupado = true)
            startForegroundService(
                Intent(this, BaixarService::class.java)
                    .setData(video)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    .putExtra("nome", nome),
            )
        }
    }

    private fun comecar(url: String, posicoes: List<Int>, nome: String, q: String, imagem: String? = null) {
        Estado.atual = Estado("Preparando…", ocupado = true)
        startForegroundService(
            Intent(this, BaixarService::class.java)
                .putExtra("url", url)
                .putExtra("posicoes", posicoes.toIntArray())
                .putExtra("nome", nome)
                .putExtra("qualidade", q)
                .putExtra("borrar", findViewById<CheckBox>(R.id.borrar).let { it.isEnabled && it.isChecked })
                .putExtra("imagem", imagem),
        )
    }

    private fun mostrar(e: Estado) {
        findViewById<Button>(R.id.baixar).isEnabled = !e.ocupado
        findViewById<Button>(R.id.converter).isEnabled = !e.ocupado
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

    private fun escolher(tipo: String, pedido: Int) {
        val i = Intent(Intent.ACTION_GET_CONTENT).setType(tipo).addCategory(Intent.CATEGORY_OPENABLE)
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(i, pedido)
        } catch (e: ActivityNotFoundException) {
            avisar("Não achei um app de fotos.")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(pedido: Int, resultado: Int, dados: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(pedido, resultado, dados)
        val uri = dados?.data
        if (resultado != RESULT_OK || uri == null) return
        if (pedido == 1) thread { salvarCapa(uri) }
        if (pedido == 3) converter(uri)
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
