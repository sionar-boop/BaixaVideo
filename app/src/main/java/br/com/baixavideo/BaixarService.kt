package br.com.baixavideo

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Mantém o download vivo com a tela apagada ou com outro app aberto. */
class BaixarService : Service() {
    private val principal = Handler(Looper.getMainLooper())
    private val avisos by lazy { getSystemService(NotificationManager::class.java) }
    private var ultimoAviso = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        avisos.createNotificationChannel(NotificationChannel(CANAL, "Downloads", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, notificacao("Preparando…", -1, true), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        val url = intent?.getStringExtra("url")
        val posicoes = intent?.getIntArrayExtra("posicoes")
        val nome = intent?.getStringExtra("nome").orEmpty()
        val imagem = intent?.getStringExtra("imagem")
        val converter = intent?.data
        val borrar = intent?.getBooleanExtra("borrar", false) ?: false
        val qualidade = intent?.getStringExtra("qualidade")
        if (converter != null) {
            if (!rodando) {
                rodando = true
                thread { trabalhar { pronto(Baixador(applicationContext).converter(converter, nome, ::andamento)) } }
            }
        } else if (url == null || qualidade == null || posicoes == null) {
            stopSelf()
        } else if (!rodando) {
            rodando = true
            thread { trabalhar { baixarTodos(url, posicoes, nome, qualidade, borrar, imagem) } }
        }
        return START_NOT_STICKY
    }

    private fun trabalhar(tarefa: () -> Estado) {
        val acordado = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "baixavideo:download")
        acordado.acquire(TimeUnit.HOURS.toMillis(4))
        val fim = try {
            tarefa()
        } catch (e: Throwable) {
            Estado(Baixador.explicarErro(e), erro = true)
        } finally {
            if (acordado.isHeld) acordado.release()
        }
        principal.post {
            rodando = false
            Estado.atual = fim
            stopForeground(STOP_FOREGROUND_REMOVE)
            avisos.notify(2, notificacao(fim.mensagem, -1, false))
            stopSelf()
        }
    }

    private fun pronto(r: Resultado) =
        Estado(juntarLinhas("Pronto: ${r.titulo}", r.aviso), arquivo = r.uri, tipo = r.tipo)

    private fun juntarLinhas(vararg linhas: String) = linhas.filter { it.isNotEmpty() }.joinToString("\n")

    private fun baixarTodos(
        url: String,
        posicoes: IntArray,
        nome: String,
        qualidade: String,
        borrar: Boolean,
        imagem: String?,
    ): Estado {
        val baixador = Baixador(applicationContext)
        val prontos = mutableListOf<Resultado>()
        var falha: Exception? = null
        posicoes.forEachIndexed { i, posicao ->
            val antes = if (posicoes.size > 1) "${i + 1} de ${posicoes.size}: " else ""
            try {
                val avisar = { msg: String, pct: Int -> andamento(antes + msg, pct) }
                prontos += if (qualidade == "imagem") {
                    baixador.baixarImagem(url, posicao, imagem, nome, avisar)
                } else {
                    baixador.baixar(url, posicao, nome, qualidade, borrar, avisar)
                }
            } catch (e: Exception) {
                falha = e
            }
        }
        val erro = falha
        if (prontos.isEmpty()) throw erro ?: IllegalStateException("Nada para baixar")
        val ultimo = prontos.last()
        val linhas = mutableListOf(
            if (posicoes.size == 1) "Pronto: ${ultimo.titulo}" else "Prontos: ${prontos.size} de ${posicoes.size}, guardados no celular.",
        )
        linhas += prontos.map { it.aviso }.filter { it.isNotEmpty() }.distinct()
        if (erro != null) linhas += Baixador.explicarErro(erro)
        val unico = posicoes.size == 1
        return Estado(
            linhas.joinToString("\n"),
            arquivo = if (unico) ultimo.uri else null,
            tipo = ultimo.tipo,
        )
    }

    private fun andamento(msg: String, pct: Int) {
        if (msg == ultimoAviso) return
        ultimoAviso = msg
        principal.post {
            Estado.atual = Estado(msg, ocupado = true, progresso = pct)
            avisos.notify(1, notificacao(msg, pct, true))
        }
    }

    private fun notificacao(texto: String, pct: Int, andando: Boolean): Notification {
        val abrir = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val b = Notification.Builder(this, CANAL)
            .setSmallIcon(R.drawable.ic_notificacao)
            .setContentTitle("Baixa Vídeo")
            .setContentText(texto)
            .setContentIntent(abrir)
            .setOngoing(andando)
            .setAutoCancel(!andando)
        if (andando) b.setProgress(100, maxOf(pct, 0), pct < 0)
        return b.build()
    }

    companion object {
        private const val CANAL = "downloads"
        private var rodando = false
    }
}
