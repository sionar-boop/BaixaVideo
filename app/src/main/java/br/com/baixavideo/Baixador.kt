package br.com.baixavideo

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class Resultado(val uri: Uri, val tipo: String, val titulo: String, val semCapa: Boolean)

/** Faz o trabalho todo: baixa, passa para MP4, põe a capa e guarda na galeria. */
class Baixador(private val ctx: Context) {

    fun baixar(url: String, qualidade: String, avisar: (String, Int) -> Unit): Resultado {
        avisar("Preparando…", -1)
        YoutubeDL.getInstance().init(ctx)
        FFmpeg.getInstance().init(ctx)
        atualizarSePreciso()

        val pasta = File(ctx.cacheDir, "baixando")
        pasta.deleteRecursively()
        pasta.mkdirs()
        try {
            avisar("Procurando o vídeo…", -1)
            YoutubeDL.getInstance().execute(
                request = pedido(url, qualidade, pasta),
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
            val titulo = arquivo.nameWithoutExtension

            if (qualidade != "mp3" && arquivo.extension.lowercase() != "mp4") {
                avisar("Convertendo para MP4…", -1)
                arquivo = virarMp4(arquivo)
            }
            var semCapa = false
            val capa = arquivoCapa(ctx)
            if (capa.isFile) {
                avisar("Colocando a capa…", -1)
                semCapa = !colocarCapa(arquivo, capa)
            }
            avisar("Guardando na galeria…", -1)
            val (uri, tipo) = guardar(arquivo)
            return Resultado(uri, tipo, titulo, semCapa)
        } finally {
            pasta.deleteRecursively()
        }
    }

    private fun pedido(url: String, qualidade: String, pasta: File): YoutubeDLRequest {
        val p = YoutubeDLRequest(url)
        p.addOption("--no-playlist")
        p.addOption("--playlist-items", "1")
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

    private fun ffmpeg(vararg args: String): Boolean {
        val bin = ctx.applicationInfo.nativeLibraryDir
        val pacotes = File(ctx.noBackupFilesDir, "youtubedl-android/packages").absolutePath
        val pb = ProcessBuilder(listOf("$bin/libffmpeg.so", "-v", "error", "-nostdin", "-y") + args)
            .redirectErrorStream(true)
        pb.environment()["LD_LIBRARY_PATH"] = "$pacotes/python/usr/lib:$pacotes/ffmpeg/usr/lib"
        pb.environment()["TMPDIR"] = ctx.cacheDir.absolutePath
        return try {
            val proc = pb.start()
            proc.inputStream.use { it.readBytes() } // esvazia a saída para o processo não travar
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
