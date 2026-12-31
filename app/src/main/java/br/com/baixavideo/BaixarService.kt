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
        val qualidade = intent?.getStringExtra("qualidade")
        if (url == null || qualidade == null) {
            stopSelf()
        } else if (!rodando) {
            rodando = true
            thread { trabalhar(url, qualidade) }
        }
        return START_NOT_STICKY
    }

    private fun trabalhar(url: String, qualidade: String) {
        val acordado = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "baixavideo:download")
        acordado.acquire(TimeUnit.HOURS.toMillis(2))
        val fim = try {
            val r = Baixador(applicationContext).baixar(url, qualidade) { msg, pct ->
                if (msg != ultimoAviso) {
                    ultimoAviso = msg
                    principal.post {
                        Estado.atual = Estado(msg, ocupado = true, progresso = pct)
                        avisos.notify(1, notificacao(msg, pct, true))
                    }
                }
            }
            val extra = if (r.semCapa) "\nNão consegui colocar a capa neste." else ""
            Estado("Pronto: ${r.titulo}$extra", arquivo = r.uri, tipo = r.tipo)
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
