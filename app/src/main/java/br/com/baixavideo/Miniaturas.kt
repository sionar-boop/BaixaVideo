package br.com.baixavideo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.widget.ImageView
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Carrega a foto de cada vídeo: a miniatura do site ou, se não houver, um quadro do vídeo. */
class Miniaturas(private val ctx: Context) {
    private val fila = Executors.newFixedThreadPool(4)
    private val principal = Handler(Looper.getMainLooper())
    private val prontas = ConcurrentHashMap<Int, Bitmap>()
    private val pedidas = ConcurrentHashMap.newKeySet<Int>()

    fun mostrar(achado: Achado, onde: ImageView, aoChegar: () -> Unit) {
        onde.setImageBitmap(prontas[achado.posicao])
        if (fila.isShutdown || !pedidas.add(achado.posicao)) return
        fila.execute {
            val foto = try {
                carregar(achado)
            } catch (e: Exception) {
                null
            }
            if (foto != null) {
                prontas[achado.posicao] = foto
                principal.post(aoChegar)
            }
        }
    }

    fun fechar() {
        fila.shutdownNow()
    }

    private fun carregar(a: Achado): Bitmap? {
        val doSite = a.miniatura?.let {
            try {
                reduzir(Internet.bytes(it))
            } catch (e: Exception) {
                null
            }
        }
        return doSite ?: a.video?.let { Baixador(ctx).quadroDe(it, a.origem) }
    }

    private fun reduzir(dados: ByteArray): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(dados, 0, dados.size, o)
        var passo = 1
        while (o.outWidth / (passo * 2) >= 480) passo *= 2
        return BitmapFactory.decodeByteArray(dados, 0, dados.size, BitmapFactory.Options().apply { inSampleSize = passo })
    }
}
