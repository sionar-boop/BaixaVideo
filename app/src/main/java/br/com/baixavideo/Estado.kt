package br.com.baixavideo

import android.net.Uri

/** O que está acontecendo com o download. O serviço escreve e a tela mostra. */
data class Estado(
    val mensagem: String = "",
    val ocupado: Boolean = false,
    /** De 0 a 100, ou -1 quando não dá para saber. */
    val progresso: Int = -1,
    val erro: Boolean = false,
    val arquivo: Uri? = null,
    val tipo: String = "",
) {
    companion object {
        /** Só muda na thread principal. */
        var atual = Estado()
            set(valor) {
                field = valor
                aoMudar?.invoke(valor)
            }
        var aoMudar: ((Estado) -> Unit)? = null
    }
}
