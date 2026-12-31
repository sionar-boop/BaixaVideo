package br.com.baixavideo

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

class Resultado(val uri: Uri, val tipo: String, val titulo: String, val aviso: String)

/** Um vídeo encontrado no link. [posicao] começa em 1. */
class Achado(
    val posicao: Int,
    val titulo: String,
    val segundos: Int,
    /** Endereço da miniatura do site. */
    val miniatura: String? = null,
    /** Endereço direto do vídeo, para tirar um quadro quando não há miniatura. */
    val video: String? = null,
    val origem: String? = null,
    /** Preenchido só quando o link leva a uma imagem, e não a um vídeo. */
    val imagem: String? = null,
)

/** Erro com texto já pronto para mostrar na tela. */
class ErroClaro(mensagem: String) : IOException(mensagem)

/** Faz o trabalho todo: baixa, passa para MP4, põe a capa e guarda na galeria. */
class Baixador(private val ctx: Context) {

    private fun preparar() {
        YoutubeDL.getInstance().init(ctx)
        FFmpeg.getInstance().init(ctx)
        atualizarSePreciso()
    }

    /** Lista os vídeos do link sem baixar nada. */
    fun procurar(url: String, qualidade: String): List<Achado> {
        if (qualidade != "imagem") return procurarVideos(url, false)
        val daPagina = try {
            Internet.imagemDe(url)
        } catch (e: Exception) {
            null
        }
        // Link direto de uma imagem: não precisa procurar mais nada.
        if (daPagina != null && daPagina.imagem == url) return listOf(daPagina)
        val achados = try {
            procurarVideos(url, true).filter { it.miniatura != null }
        } catch (e: YoutubeDLException) {
            if (daPagina == null) throw e
            emptyList()
        }
        if (achados.isNotEmpty()) return achados
        return listOf(daPagina ?: throw ErroClaro("Não achei nenhuma imagem nesse link."))
    }

    private fun procurarVideos(url: String, aceitarSemVideo: Boolean): List<Achado> {
        preparar()
        val p = YoutubeDLRequest(url)
        p.addOption("--no-playlist")
        p.addOption("--flat-playlist")
        p.addOption("--playlist-items", "1:$MAXIMO")
        if (aceitarSemVideo) p.addOption("--ignore-no-formats-error")
        p.addOption("--dump-single-json")
        val saida = YoutubeDL.getInstance().execute(
            request = p, processId = null, redirectErrorStream = false, callback = null,
        ).out
        return lerAchados(saida)
    }

    /** [nome] vazio mantém o título original. */
    fun baixar(url: String, posicao: Int, nome: String, qualidade: String, borrar: Boolean, avisar: (String, Int) -> Unit): Resultado {
        avisar("Preparando…", -1)
        preparar()

        return naPasta { pasta ->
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
            arquivo = renomear(arquivo, nome)

            if (qualidade != "mp3" && arquivo.extension.lowercase() != "mp4") {
                avisar("Convertendo para MP4…", -1)
                arquivo = virarMp4(arquivo)
            }
            var aviso = ""
            if (borrar && qualidade != "mp3") {
                avisar("Procurando rostos…", -1)
                if (!borrarRostos(arquivo, avisar)) aviso = "Não achei nenhum rosto para borrar."
            }
            val capa = arquivoCapa(ctx)
            if (capa.isFile) {
                avisar("Colocando a capa…", -1)
                if (qualidade != "mp3") aviso = juntar(aviso, capaNaAbertura(arquivo, capa, avisar))
                if (!colocarCapa(arquivo, capa)) aviso = juntar(aviso, "Não consegui colocar a capa neste.")
            }
            avisar("Guardando na galeria…", -1)
            entregar(arquivo, aviso)
        }
    }

    private fun juntar(a: String, b: String) = listOf(a, b).filter { it.isNotEmpty() }.joinToString("\n")

    /** Baixa só a imagem do link. */
    fun baixarImagem(url: String, posicao: Int, direta: String?, nome: String, avisar: (String, Int) -> Unit): Resultado {
        avisar("Baixando a imagem…", -1)
        return naPasta { pasta ->
            val arquivo = if (direta != null) {
                Internet.baixarImagem(direta, pasta)
            } else {
                preparar()
                val p = YoutubeDLRequest(url)
                p.addOption("--no-playlist")
                p.addOption("--playlist-items", posicao.toString())
                p.addOption("--ignore-no-formats-error")
                p.addOption("--skip-download")
                p.addOption("--write-thumbnail")
                p.addOption("--no-write-playlist-metafiles")
                p.addOption("--convert-thumbnails", "jpg")
                p.addOption("--windows-filenames")
                p.addOption("-o", pasta.absolutePath + "/%(title).60B.%(ext)s")
                YoutubeDL.getInstance().execute(request = p, processId = null, redirectErrorStream = false, callback = null)
                pasta.listFiles()?.filter { it.isFile }?.maxByOrNull { it.length() }
                    ?: throw ErroClaro("Não achei nenhuma imagem nesse link.")
            }
            entregar(renomear(arquivo, nome), "")
        }
    }

    /** Tira o som de um vídeo que já está no celular e guarda em MP3. */
    fun converter(video: Uri, nome: String, avisar: (String, Int) -> Unit): Resultado {
        avisar("Abrindo o vídeo…", -1)
        FFmpeg.getInstance().init(ctx)
        YoutubeDL.getInstance().init(ctx)
        return naPasta { pasta ->
            val copia = File(pasta, "original")
            val entrada = ctx.contentResolver.openInputStream(video) ?: throw ErroClaro("Não consegui abrir esse vídeo.")
            entrada.use { e -> copia.outputStream().use { e.copyTo(it) } }
            val leitor = MediaMetadataRetriever()
            val ms = try {
                leitor.setDataSource(copia.path)
                if (leitor.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) != "yes") {
                    throw ErroClaro("Esse vídeo não tem som para converter.")
                }
                leitor.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toIntOrNull() ?: 0
            } catch (e: RuntimeException) {
                throw ErroClaro("Não consegui abrir esse vídeo.")
            } finally {
                leitor.release()
            }
            val mp3 = File(pasta, nome.ifEmpty { "Audio" } + ".mp3")
            val ok = ffmpeg(
                "-progress", "pipe:1", "-i", copia.path, "-map", "0:a:0", "-c:a", "libmp3lame", "-b:a", "192k", mp3.path,
                aoLer = progresso("Convertendo para MP3", ms, avisar),
            )
            if (!ok) throw ErroClaro("Não consegui converter esse vídeo.")
            val capa = arquivoCapa(ctx)
            val aviso = if (capa.isFile && !colocarCapa(mp3, capa)) "Não consegui colocar a capa neste." else ""
            entregar(mp3, aviso)
        }
    }

    fun nomeDe(uri: Uri): String {
        val nome = try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        } catch (e: Exception) {
            null
        }
        return nome.orEmpty().substringBeforeLast('.')
    }

    /** Um quadro do vídeo direto da internet, sem baixar o vídeo todo. */
    fun quadroDe(video: String, origem: String?): Bitmap? {
        val foto = File.createTempFile("quadro", ".jpg", ctx.cacheDir)
        val antes = if (origem != null) arrayOf("-headers", "Referer: $origem\r\n") else emptyArray()
        try {
            for (segundo in listOf("1", "0")) {
                val ok = ffmpeg(
                    "-rw_timeout", "15000000", *antes, "-ss", segundo, "-i", video,
                    "-frames:v", "1", "-vf", "scale=480:-2", "-update", "1", foto.path,
                )
                if (ok && foto.length() > 0) return BitmapFactory.decodeFile(foto.path)
            }
            return null
        } finally {
            foto.delete()
        }
    }

    private fun naPasta(fazer: (File) -> Resultado): Resultado {
        val pasta = File(ctx.cacheDir, "baixando")
        pasta.deleteRecursively()
        pasta.mkdirs()
        try {
            return fazer(pasta)
        } finally {
            pasta.deleteRecursively()
        }
    }

    private fun renomear(arquivo: File, nome: String): File {
        if (nome.isEmpty()) return arquivo
        val novo = File(arquivo.parentFile, nome + "." + arquivo.extension)
        return if (arquivo.renameTo(novo)) novo else arquivo
    }

    private fun entregar(arquivo: File, aviso: String): Resultado {
        val (uri, tipo) = guardar(arquivo)
        return Resultado(uri, tipo, arquivo.nameWithoutExtension, aviso)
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

    private fun processo(vararg args: String): ProcessBuilder {
        val bin = ctx.applicationInfo.nativeLibraryDir
        val pacotes = File(ctx.noBackupFilesDir, "youtubedl-android/packages").absolutePath
        val pb = ProcessBuilder(listOf("$bin/libffmpeg.so", "-v", "error", "-nostdin", "-y") + args)
        pb.environment()["LD_LIBRARY_PATH"] = "$pacotes/python/usr/lib:$pacotes/ffmpeg/usr/lib"
        pb.environment()["TMPDIR"] = ctx.cacheDir.absolutePath
        return pb
    }

    private fun ffmpeg(vararg args: String, aoLer: ((String) -> Unit)? = null): Boolean {
        return try {
            val proc = processo(*args).redirectErrorStream(true).start()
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

    private class Medida(val largura: Int, val altura: Int, val ms: Int, val temAudio: Boolean)

    private fun medir(arquivo: File): Medida {
        val leitor = MediaMetadataRetriever()
        try {
            leitor.setDataSource(arquivo.path)
            fun ler(chave: Int) = leitor.extractMetadata(chave)?.toIntOrNull() ?: 0
            val l = ler(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH) / 2 * 2
            val a = ler(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT) / 2 * 2
            if (l == 0 || a == 0) throw IOException("Não consegui ler o vídeo.")
            val virado = ler(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) % 180 != 0
            return Medida(
                if (virado) a else l,
                if (virado) l else a,
                ler(MediaMetadataRetriever.METADATA_KEY_DURATION),
                leitor.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes",
            )
        } finally {
            leitor.release()
        }
    }

    /** Transforma as linhas de -progress do ffmpeg em porcentagem. */
    private fun progresso(texto: String, ms: Int, avisar: (String, Int) -> Unit): (String) -> Unit = { linha ->
        val us = linha.substringAfter("out_time_us=", "").toLongOrNull()
        if (us != null && ms > 0) {
            val pct = (us / 10 / ms).toInt().coerceIn(0, 99)
            avisar("$texto $pct%", pct)
        }
    }

    /**
     * Pastas e galerias mostram um quadro do vídeo, não a capa gravada no arquivo. O Android usa
     * como miniatura o quadro-chave mais pesado entre os 20 primeiros. Por isso a capa entra como
     * uma abertura curta em que todo quadro é chave: os 20 primeiros são sempre a capa.
     * É preciso recodificar, então vídeos longos ficam de fora.
     * Devolve um aviso para a tela, ou vazio se deu certo.
     */
    private fun capaNaAbertura(arquivo: File, capa: File, avisar: (String, Int) -> Unit): String {
        val falhou = "Este pode ficar sem a capa nas pastas."
        val quadro = File(ctx.cacheDir, "quadro.png")
        val temp = File(ctx.cacheDir, "comquadro.mp4")
        try {
            val m = medir(arquivo)
            if (m.ms > LIMITE_MS) return "Vídeo com mais de 20 minutos: a capa pode não aparecer nas pastas."
            desenharQuadro(capa, m.largura, m.altura, quadro)
            val som = if (m.temAudio) {
                arrayOf("-map", "0:a:0", "-af", "adelay=$ABERTURA_MS:all=1", "-c:a", "aac", "-b:a", "192k")
            } else {
                emptyArray()
            }
            val ok = ffmpeg(
                "-progress", "pipe:1", "-i", arquivo.path,
                "-loop", "1", "-framerate", "30", "-t", "${ABERTURA_MS / 1000.0}", "-i", quadro.path,
                "-filter_complex",
                "[1:v]format=yuv420p,setsar=1[c];[0:v:0]crop=trunc(iw/2)*2:trunc(ih/2)*2,format=yuv420p,setsar=1[v];" +
                    "[c][v]concat=n=2:v=1:a=0[s]",
                "-map", "[s]", *som, "-c:v", "libx264", "-preset", "veryfast", "-crf", "20",
                "-force_key_frames", "expr:lte(t,${ABERTURA_MS / 1000.0})",
                "-video_track_timescale", "90000", "-movflags", "+faststart", temp.path,
                aoLer = progresso("Colocando a capa", m.ms + ABERTURA_MS, avisar),
            )
            return if (ok && temp.renameTo(arquivo)) "" else falhou
        } catch (e: Exception) {
            return falhou
        } finally {
            quadro.delete()
            temp.delete()
        }
    }

    /**
     * Borra todos os rostos encontrados. Procura rostos 10 vezes por segundo, monta uma máscara
     * em preto e branco e mistura o vídeo com uma cópia bem borrada dele onde a máscara é branca.
     * Se falhar, lança erro: o vídeo nunca é guardado como se estivesse borrado.
     * Devolve false quando nenhum rosto foi achado.
     */
    private fun borrarRostos(arquivo: File, avisar: (String, Int) -> Unit): Boolean {
        val m = medir(arquivo)
        if (m.ms > LIMITE_MS) throw IOException("para borrar rostos, o vídeo precisa ter até 20 minutos.")
        val k = minOf(1f, 640f / maxOf(m.largura, m.altura))
        val l = maxOf(2, (m.largura * k).toInt() / 2 * 2)
        val a = maxOf(2, (m.altura * k).toInt() / 2 * 2)
        val rostos = acharRostos(arquivo, l, a, m.ms, avisar)
        if (rostos.all { it.isEmpty() }) return false

        val mascara = File(ctx.cacheDir, "mascara.gray")
        val temp = File(ctx.cacheDir, "borrado.mp4")
        try {
            val ml = l / 4
            val ma = a / 4
            desenharMascara(rostos, ml, ma, mascara)
            val baixa = maxOf(2, 32 * m.altura / m.largura)
            val tamanho = "${m.largura}:${m.altura}"
            val ok = ffmpeg(
                "-progress", "pipe:1", "-i", arquivo.path,
                "-f", "rawvideo", "-pix_fmt", "gray", "-video_size", "${ml}x$ma", "-framerate", "$POR_SEGUNDO", "-i", mascara.path,
                "-filter_complex",
                "[0:v:0]scale=$tamanho,format=gbrp,split[n][x];" +
                    "[x]scale=32:$baixa:flags=area,scale=$tamanho:flags=bilinear[b];" +
                    "[1:v]scale=$tamanho:flags=bilinear,format=gbrp[k];" +
                    "[n][b][k]maskedmerge,format=yuv420p[s]",
                "-map", "[s]", "-map", "0:a:0?", "-c:v", "libx264", "-preset", "veryfast", "-crf", "18",
                "-c:a", "copy", temp.path,
                aoLer = progresso("Borrando os rostos", m.ms, avisar),
            )
            if (!ok || !temp.renameTo(arquivo)) throw IOException("não consegui borrar os rostos deste vídeo.")
            return true
        } finally {
            mascara.delete()
            temp.delete()
        }
    }

    /** Para cada amostra do vídeo, os rostos achados, em coordenadas de 0 a 1. */
    private fun acharRostos(arquivo: File, l: Int, a: Int, ms: Int, avisar: (String, Int) -> Unit): List<List<RectF>> {
        val detector = FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
                .setMinFaceSize(0.05f)
                .build(),
        )
        val proc = processo("-i", arquivo.path, "-an", "-vf", "fps=$POR_SEGUNDO,scale=$l:$a", "-f", "rawvideo", "-pix_fmt", "rgba", "pipe:1")
            .redirectError(File("/dev/null"))
            .start()
        val total = maxOf(1, ms * POR_SEGUNDO / 1000)
        val achados = mutableListOf<List<RectF>>()
        val bytes = ByteArray(l * a * 4)
        val foto = Bitmap.createBitmap(l, a, Bitmap.Config.ARGB_8888)
        try {
            proc.inputStream.buffered().use { entrada ->
                while (lerTudo(entrada, bytes)) {
                    foto.copyPixelsFromBuffer(ByteBuffer.wrap(bytes))
                    val rostos = Tasks.await(detector.process(InputImage.fromBitmap(foto, 0)))
                    achados += rostos.map {
                        val c = it.boundingBox
                        RectF(c.left / l.toFloat(), c.top / a.toFloat(), c.right / l.toFloat(), c.bottom / a.toFloat())
                    }
                    val pct = (achados.size * 100 / total).coerceIn(0, 99)
                    avisar("Procurando rostos $pct%", pct)
                }
            }
            if (proc.waitFor() != 0 || achados.isEmpty()) throw IOException("não consegui procurar rostos neste vídeo.")
        } finally {
            proc.destroy()
            detector.close()
        }
        return achados
    }

    private fun lerTudo(entrada: InputStream, bytes: ByteArray): Boolean {
        var lidos = 0
        while (lidos < bytes.size) {
            val n = entrada.read(bytes, lidos, bytes.size - lidos)
            if (n < 0) return false
            lidos += n
        }
        return true
    }

    private fun desenharMascara(rostos: List<List<RectF>>, l: Int, a: Int, para: File) {
        val foto = Bitmap.createBitmap(l, a, Bitmap.Config.ARGB_8888)
        val tela = Canvas(foto)
        val branco = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        val pontos = IntArray(l * a)
        val linha = ByteArray(l * a)
        para.outputStream().buffered().use { saida ->
            for (i in rostos.indices) {
                tela.drawColor(Color.BLACK)
                // Junta os vizinhos: cobre o movimento e os instantes em que o rosto não foi achado.
                for (j in maxOf(0, i - FOLGA)..minOf(rostos.lastIndex, i + FOLGA)) {
                    for (r in rostos[j]) {
                        val dx = r.width() * 0.3f
                        val dy = r.height() * 0.3f
                        tela.drawOval((r.left - dx) * l, (r.top - dy) * a, (r.right + dx) * l, (r.bottom + dy) * a, branco)
                    }
                }
                foto.getPixels(pontos, 0, l, 0, 0, l, a)
                for (p in pontos.indices) linha[p] = pontos[p].toByte()
                saida.write(linha)
            }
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
            "jpg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            else -> "video/mp4"
        }
        val disco = MediaStore.VOLUME_EXTERNAL_PRIMARY
        val (colecao, raiz) = when {
            audio -> MediaStore.Audio.Media.getContentUri(disco) to Environment.DIRECTORY_MUSIC
            tipo.startsWith("image/") -> MediaStore.Images.Media.getContentUri(disco) to Environment.DIRECTORY_PICTURES
            else -> MediaStore.Video.Media.getContentUri(disco) to Environment.DIRECTORY_MOVIES
        }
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
        private const val ABERTURA_MS = 1200
        private const val POR_SEGUNDO = 10
        private const val FOLGA = 3
        private const val LIMITE_MS = 20 * 60 * 1000

        fun lerAchados(json: String): List<Achado> {
            val raiz = JSONObject(json.substring(maxOf(0, json.indexOf('{'))))
            fun achado(o: JSONObject, posicao: Int) = Achado(
                posicao,
                if (o.isNull("title")) "Vídeo $posicao" else o.getString("title"),
                if (o.isNull("duration")) 0 else o.optDouble("duration", 0.0).toInt(),
                miniatura = miniatura(o),
                video = videoDireto(o),
                origem = o.optJSONObject("http_headers")?.optString("Referer")?.ifEmpty { null },
            )
            val lista = raiz.optJSONArray("entries") ?: return listOf(achado(raiz, 1))
            val achados = (0 until lista.length()).mapNotNull { i -> lista.optJSONObject(i)?.let { achado(it, i + 1) } }
            if (achados.isEmpty()) throw IOException("Unsupported URL")
            return achados
        }

        /** A menor miniatura que ainda fica nítida; as listas vêm da pior para a melhor. */
        private fun miniatura(o: JSONObject): String? {
            val lista = o.optJSONArray("thumbnails")
            val itens = (0 until (lista?.length() ?: 0)).mapNotNull { lista?.optJSONObject(it) }
                .filter { it.optString("url").startsWith("http") }
            val boa = itens.filter { it.optInt("width") >= 320 }.minByOrNull { it.optInt("width") } ?: itens.lastOrNull()
            if (boa != null) return boa.getString("url")
            return if (o.isNull("thumbnail")) null else o.optString("thumbnail").ifEmpty { null }
        }

        private fun videoDireto(o: JSONObject): String? {
            val lista = o.optJSONArray("formats") ?: return null
            return (0 until lista.length()).mapNotNull { lista.optJSONObject(it) }
                .firstOrNull { it.optString("vcodec") != "none" && it.optString("url").startsWith("http") }
                ?.getString("url")
        }

        /** Tira o que não pode em nome de arquivo. */
        fun limparNome(nome: String) =
            nome.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ").replace(Regex("\\s+"), " ").trim(' ', '.').take(60).trim()

        fun arquivoCapa(ctx: Context) = File(ctx.filesDir, "capa.jpg")

        fun explicarErro(e: Throwable): String {
            val tudo = e.message.orEmpty()
            if (e is ErroClaro) return tudo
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
