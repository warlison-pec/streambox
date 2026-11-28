package com.pecbox.streambox.player

import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList

/**
 * O que o aparelho decodifica de verdade (consultado no Android, não pelo nome do modelo).
 * Usado na conversão: se o aparelho toca o vídeo do arquivo, o servidor só copia o vídeo
 * (reembala em HLS) em vez de recodificar com o codificador fraco da GPU.
 */
object DeviceCodecs {
    private val decoders by lazy {
        runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder } }
            .getOrDefault(emptyList())
    }

    private fun supports(mime: String) = decoders.any { info -> info.supportedTypes.any { it.equals(mime, true) } }

    private fun supportsProfile(mime: String, profile: Int) = decoders.any { info ->
        info.supportedTypes.any { it.equals(mime, true) } &&
            runCatching { info.getCapabilitiesForType(mime).profileLevels.any { it.profile == profile } }.getOrDefault(false)
    }

    val hevc by lazy { supports("video/hevc") }
    val hevc10 by lazy { supportsProfile("video/hevc", CodecProfileLevel.HEVCProfileMain10) }

    /** O aparelho decodifica este vídeo do arquivo (codec do Jellyfin + bits por cor)? */
    fun canDecode(codec: String?, bitDepth: Int?): Boolean = when (codec?.lowercase()) {
        "hevc", "h265" -> if ((bitDepth ?: 8) > 8) hevc10 else hevc
        else -> false      // H.264 o servidor já copia sozinho; os outros a conversão não aceita copiar
    }
}
