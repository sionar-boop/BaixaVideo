package br.com.baixavideo

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class Resultado(val uri: Uri, val tipo: String, val titulo: String, val aviso: String)

/** Um vídeo encontrado no link. [posicao] começa em 1. */
class Achado(val posicao: Int, val titulo: String, val segundos: Int)

/** Faz o trabalho todo: baixa, passa para MP4, põe a capa e guarda na galeria. */
class Baixador(private val ctx: Context) {

    private fun preparar() {
        YoutubeDL.getInstance().init(ctx)
        FFmpeg.getInstance().init(ctx)
        atualizarSePreciso()
    }

    /** Lista os vídeos do link sem baixar nada. */
    fun procurar(url: String): List<Achado> {
        preparar()
        val p = YoutubeDLRequest(url)
        p.addOption("--no-playlist")
        p.addOption("--flat-playlist")
        p.addOption("--playlist-items", "1:$MAXIMO")
        p.addOption("--dump-single-json")
        val saida = YoutubeDL.getInstance().execute(
            request = p, processId = null, redirectErrorStream = false, callback = null,
        ).out
        return lerAchados(saida)
    }

    /** [nome] vazio mantém o título original. */
    fun baixar(url: String, posicao: Int, nome: String, qualidade: String, avisar: (String, Int) -> Unit): Resultado {
        avisar("Preparando…", -1)
        preparar()

        val pasta = File(ctx.cacheDir, "baixando")
        pasta.deleteRecursively()
        pasta.mkdirs()
        try {
            avisar("Procurando o vídeo…", -1)
            YoutubeDL.getInstance().execute(
                request = pedido(url, posicao, qualidade, pasta),
                processId = null,
                redirectErrorStream = false,
            ) { pct, _, linha ->
                if (linha.startsWith("[download]") && pct >= 0) {
                    avisar("Baixando ${pct.toInt()}%", pct.toInt())
                } else if (linha.startsWith("[Merger]") || linha.startsWith("[ExtractAudio]")) {
                    avisar("Finalizando…", -1)
                }
            }
            var arquivo = pasta.listFiles()?.filter { it.isFile && it.extension != "part" }?.maxByOrNull { it.length() }
                ?: throw IOException("Unsupported URL")
            if (nome.isNotEmpty()) {
                val novo = File(pasta, nome + "." + arquivo.extension)
                if (arquivo.renameTo(novo)) arquivo = novo
            }
            val titulo = arquivo.nameWithoutExtension

            if (qualidade != "mp3" && arquivo.extension.lowercase() != "mp4") {
                avisar("Convertendo para MP4…", -1)
                arquivo = virarMp4(arquivo)
            }
            var aviso = ""
            val capa = arquivoCapa(ctx)
            if (capa.isFile) {
                avisar("Colocando a capa…", -1)
                if (qualidade != "mp3") aviso = capaNoPrimeiroQuadro(arquivo, capa, avisar)
                if (!colocarCapa(arquivo, capa)) aviso = "Não consegui colocar a capa neste."
            }
            avisar("Guardando na galeria…", -1)
            val (uri, tipo) = guardar(arquivo)
            return Resultado(uri, tipo, titulo, aviso)
        } finally {
            pasta.deleteRecursively()
        }
    }

    private fun pedido(url: String, posicao: Int, qualidade: String, pasta: File): YoutubeDLRequest {
        val p = YoutubeDLRequest(url)
        p.addOption("--no-playlist")
        p.addOption("--playlist-items", posicao.toString())
        p.addOption("--no-mtime")
        p.addOption("--windows-filenames")
        p.addOption("-o", pasta.absolutePath + "/%(title).60B.%(ext)s")
        if (qualidade == "mp3") {
            p.addOption("-f", "bestaudio/best")
            p.addOption("--extract-audio")
            p.addOption("--audio-format", "mp3")
            p.addOption("--audio-quality", "192K")
        } else {
            val altura = if (qualidade == "melhor") "res" else "res:$qualidade"
            p.addOption("-f", "bv*+ba/b")
            // H.264 + AAC abre em qualquer celular e editor.
            p.addOption("-S", "$altura,vcodec:h264,acodec:aac")
            p.addOption("--merge-output-format", "mp4")
        }
        return p
    }

    /** Os sites mudam sempre; o yt-dlp se atualiza no máximo uma vez por dia. */
    private fun atualizarSePreciso() {
        val prefs = ctx.getSharedPreferences("app", Context.MODE_PRIVATE)
        val agora = System.currentTimeMillis()
        if (agora - prefs.getLong("atualizado", 0) < TimeUnit.DAYS.toMillis(1)) return
        try {
            YoutubeDL.getInstance().updateYoutubeDL(ctx, YoutubeDL.UpdateChannel._STABLE)
            prefs.edit().putLong("atualizado", agora).apply()
        } catch (e: Exception) {
            // Sem atualização, segue com a versão que já tem.
        }
    }

    private fun ffmpeg(vararg args: String, aoLer: ((String) -> Unit)? = null): Boolean {
        val bin = ctx.applicationInfo.nativeLibraryDir
        val pacotes = File(ctx.noBackupFilesDir, "youtubedl-android/packages").absolutePath
        val pb = ProcessBuilder(listOf("$bin/libffmpeg.so", "-v", "error", "-nostdin", "-y") + args)
            .redirectErrorStream(true)
        pb.environment()["LD_LIBRARY_PATH"] = "$pacotes/python/usr/lib:$pacotes/ffmpeg/usr/lib"
        pb.environment()["TMPDIR"] = ctx.cacheDir.absolutePath
        return try {
            val proc = pb.start()
            // Ler tudo também evita que o processo trave com a saída cheia.
            proc.inputStream.bufferedReader().forEachLine { aoLer?.invoke(it) }
            proc.waitFor() == 0
        } catch (e: IOException) {
            false
        }
    }

    private fun virarMp4(de: File): File {
        val para = File(de.parentFile, de.nameWithoutExtension + ".mp4")
        val base = arrayOf("-i", de.path, "-map", "0:v:0", "-map", "0:a:0?")
        val ok = ffmpeg(*base, "-c", "copy", para.path) ||
            ffmpeg(
                *base, "-c:v", "libx264", "-preset", "veryfast", "-crf", "20", "-pix_fmt", "yuv420p",
                "-vf", "pad=ceil(iw/2)*2:ceil(ih/2)*2", "-c:a", "aac", para.path,
            )
        if (ok) return para
        para.delete()
        return de
    }

    /**
     * Galerias mostram um quadro do vídeo, não a capa gravada no arquivo. Aqui a capa vira o
     * primeiro quadro, com qualidade alta: o Android escolhe o maior dos primeiros quadros-chave
     * como miniatura. É preciso recodificar, por isso vídeos longos ficam de fora.
     * Devolve um aviso para a tela, ou vazio se deu certo.
     */
    private fun capaNoPrimeiroQuadro(arquivo: File, capa: File, avisar: (String, Int) -> Unit): String {
        val falhou = "Este pode ficar sem a capa na galeria."
        val quadro = File(ctx.cacheDir, "quadro.png")
        val temp = File(ctx.cacheDir, "comquadro.mp4")
        try {
            val leitor = MediaMetadataRetriever()
            val (tamanho, ms) = try {
                leitor.setDataSource(arquivo.path)
                fun ler(chave: Int) = leitor.extractMetadata(chave)?.toIntOrNull() ?: 0
                val l = ler(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                val a = ler(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                val deitado = ler(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) % 180 != 0
                (if (deitado) a to l else l to a) to ler(MediaMetadataRetriever.METADATA_KEY_DURATION)
            } finally {
                leitor.release()
            }
            if (ms > LIMITE_MS) return "Vídeo com mais de 20 minutos: a capa pode não aparecer na galeria."
            val largura = tamanho.first / 2 * 2
            val altura = tamanho.second / 2 * 2
            if (largura == 0 || altura == 0) return falhou
            desenharQuadro(capa, largura, altura, quadro)

            val ok = ffmpeg(
                "-progress", "pipe:1", "-i", arquivo.path, "-i", quadro.path,
                "-filter_complex",
                "[0:v:0]crop=trunc(iw/2)*2:trunc(ih/2)*2[v];[v][1:v]overlay=0:0:enable='eq(n,0)',format=yuv420p[s]",
                "-map", "[s]", "-map", "0:a:0?", "-c:v", "libx264", "-preset", "veryfast", "-crf", "20",
                "-force_key_frames", "expr:lte(n,1)", "-x264-params", "zones=0,0,q=1",
                "-c:a", "copy", "-movflags", "+faststart", temp.path,
            ) { linha ->
                val us = linha.substringAfter("out_time_us=", "").toLongOrNull()
                if (us != null && ms > 0) {
                    val pct = (us / 10 / ms).toInt().coerceIn(0, 99)
                    avisar("Colocando a capa $pct%", pct)
                }
            }
            return if (ok && temp.renameTo(arquivo)) "" else falhou
        } catch (e: Exception) {
            return falhou
        } finally {
            quadro.delete()
            temp.delete()
        }
    }

    /** Capa inteira no centro; se a proporção for outra, o fundo é ela mesma desfocada. */
    private fun desenharQuadro(capa: File, largura: Int, altura: Int, para: File) {
        val foto = BitmapFactory.decodeFile(capa.path) ?: throw IOException("Capa inválida")
        val saida = Bitmap.createBitmap(largura, altura, Bitmap.Config.ARGB_8888)
        val tela = Canvas(saida)
        val tinta = Paint(Paint.FILTER_BITMAP_FLAG)
        fun area(k: Float): Rect {
            val l = (foto.width * k).toInt()
            val a = (foto.height * k).toInt()
            return Rect((largura - l) / 2, (altura - a) / 2, (largura + l) / 2, (altura + a) / 2)
        }
        val kl = largura.toFloat() / foto.width
        val ka = altura.toFloat() / foto.height
        val mini = Bitmap.createScaledBitmap(foto, 24, 24, true)
        tela.drawBitmap(mini, null, area(maxOf(kl, ka) * 1.05f), tinta)
        tela.drawColor(Color.argb(90, 0, 0, 0))
        tela.drawBitmap(foto, null, area(minOf(kl, ka)), tinta)
        para.outputStream().use { saida.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Grava a capa dentro do arquivo, sem recomprimir. */
    private fun colocarCapa(arquivo: File, capa: File): Boolean {
        val temp = File(ctx.cacheDir, "comcapa." + arquivo.extension)
        val ok = if (arquivo.extension == "mp3") {
            ffmpeg(
                "-i", arquivo.path, "-i", capa.path, "-map", "0:a", "-map", "1:v", "-c", "copy",
                "-id3v2_version", "3", "-metadata:s:v", "title=Album cover",
                "-metadata:s:v", "comment=Cover (front)", "-disposition:v:0", "attached_pic", temp.path,
            )
        } else {
            ffmpeg(
                "-i", arquivo.path, "-i", capa.path, "-map", "0:v:0", "-map", "0:a?", "-map", "1:v",
                "-c", "copy", "-disposition:v:1", "attached_pic", "-movflags", "+faststart", temp.path,
            )
        }
        if (ok && temp.renameTo(arquivo)) return true
        temp.delete()
        return false
    }

    private fun guardar(arquivo: File): Pair<Uri, String> {
        val audio = arquivo.extension == "mp3"
        val tipo = when (arquivo.extension.lowercase()) {
            "mp3" -> "audio/mpeg"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            else -> "video/mp4"
        }
        val colecao = if (audio) {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val raiz = if (audio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
        val dados = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, arquivo.name)
            put(MediaStore.MediaColumns.MIME_TYPE, tipo)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$raiz/Baixa Video")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val cr = ctx.contentResolver
        val uri = cr.insert(colecao, dados) ?: throw IOException("Não consegui guardar na galeria.")
        try {
            val saida = cr.openOutputStream(uri) ?: throw IOException("Não consegui guardar na galeria.")
            saida.use { s -> arquivo.inputStream().use { it.copyTo(s) } }
            cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            cr.delete(uri, null, null)
            throw e
        }
        return uri to tipo
    }

    companion object {
        private const val MAXIMO = 100
        private const val LIMITE_MS = 20 * 60 * 1000

        fun lerAchados(json: String): List<Achado> {
            val raiz = JSONObject(json.substring(maxOf(0, json.indexOf('{'))))
            fun achado(o: JSONObject, posicao: Int) = Achado(
                posicao,
                if (o.isNull("title")) "Vídeo $posicao" else o.getString("title"),
                if (o.isNull("duration")) 0 else o.optDouble("duration", 0.0).toInt(),
            )
            val lista = raiz.optJSONArray("entries") ?: return listOf(achado(raiz, 1))
            val achados = (0 until lista.length()).mapNotNull { i -> lista.optJSONObject(i)?.let { achado(it, i + 1) } }
            if (achados.isEmpty()) throw IOException("Unsupported URL")
            return achados
        }

        /** Tira o que não pode em nome de arquivo. */
        fun limparNome(nome: String) =
            nome.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ").replace(Regex("\\s+"), " ").trim(' ', '.').take(60).trim()

        fun arquivoCapa(ctx: Context) = File(ctx.filesDir, "capa.jpg")

        fun explicarErro(e: Throwable): String {
            val tudo = e.message.orEmpty()
            val texto = tudo.lines().lastOrNull { it.startsWith("ERROR:") }?.removePrefix("ERROR:")?.trim() ?: tudo.trim()
            val t = texto.lowercase()
            fun tem(vararg p: String) = p.any { it in t }
            return when {
                tem("unsupported url", "no video formats", "no video could be found") -> "Não achei nenhum vídeo nesse link."
                tem("no space", "enospc") -> "Falta espaço no celular."
                tem("drm") -> "Esse vídeo é protegido (DRM) e não dá para baixar."
                tem("private", "login", "log in", "sign in", "cookies") ->
                    "O site pede login para ver esse vídeo. Só dá para baixar vídeos públicos."
                tem("unavailable", "404", "removed") -> "Esse vídeo não está disponível ou foi apagado."
                tem("resolve", "timed out", "connection", "no address") -> "Não consegui conectar ao site. Confira a internet e o link."
                tem("403", "429") -> "O site recusou o download. Tente de novo mais tarde."
                else -> "Não deu para baixar: " + texto.take(250)
            }
        }
    }
}
