package br.com.baixavideo

import android.text.Html
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Pedidos simples de página e imagem, sem passar pelo yt-dlp. */
object Internet {
    private const val NAVEGADOR =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"
    private const val MAX_PAGINA = 3_000_000

    private fun <T> abrir(url: String, usar: (HttpURLConnection) -> T): T {
        val c = URL(url.replaceFirst("http://", "https://")).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 15_000
        c.setRequestProperty("User-Agent", NAVEGADOR)
        try {
            if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode}")
            return usar(c)
        } finally {
            c.disconnect()
        }
    }

    fun bytes(url: String): ByteArray = abrir(url) { c -> c.inputStream.use { it.readBytes() } }

    /** Endereço da imagem do link: o próprio link, se for imagem, ou a foto de destaque da página. */
    fun imagemDe(url: String): Achado? = abrir(url) { c ->
        if (c.contentType.orEmpty().startsWith("image/")) {
            val nome = c.url.path.substringAfterLast('/').substringBeforeLast('.')
            return@abrir Achado(0, nome.ifEmpty { "Imagem" }, 0, miniatura = url, imagem = url)
        }
        val pagina = c.inputStream.use { entrada ->
            val saida = java.io.ByteArrayOutputStream()
            val parte = ByteArray(16_384)
            while (saida.size() < MAX_PAGINA) {
                val n = entrada.read(parte)
                if (n < 0) break
                saida.write(parte, 0, n)
            }
            saida.toString("UTF-8")
        }
        val foto = meta(pagina, "og:image") ?: meta(pagina, "twitter:image") ?: return@abrir null
        val inteiro = URL(c.url, foto).toString()
        Achado(0, meta(pagina, "og:title") ?: "Imagem", 0, miniatura = inteiro, imagem = inteiro)
    }

    /** Baixa a imagem para [pasta] com a extensão certa. */
    fun baixarImagem(url: String, pasta: File): File = abrir(url) { c ->
        val ext = when (c.contentType.orEmpty().substringBefore(';').trim()) {
            "image/jpeg", "image/jpg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            else -> throw IOException("Unsupported URL")
        }
        val arquivo = File(pasta, "Imagem.$ext")
        c.inputStream.use { entrada -> arquivo.outputStream().use { entrada.copyTo(it) } }
        arquivo
    }

    fun meta(pagina: String, nome: String): String? {
        val tag = Regex("<meta\\b[^>]*?(?:property|name)\\s*=\\s*[\"']${Regex.escape(nome)}[\"'][^>]*>", RegexOption.IGNORE_CASE)
            .find(pagina)?.value ?: return null
        val valor = Regex("content\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')", RegexOption.IGNORE_CASE).find(tag) ?: return null
        val texto = valor.groupValues[1].ifEmpty { valor.groupValues[2] }
        return Html.fromHtml(texto, Html.FROM_HTML_MODE_LEGACY).toString().trim().ifEmpty { null }
    }
}
