package com.pecbox.streambox.data

import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Ponte do STRM Indexer (rotas /strm-api). Autentica com o token do próprio usuário do Jellyfin;
 * o indexador confere esse token no servidor. Nenhuma chave fica no app.
 */
class IndexerApi(private val s: Session) {

    val enabled: Boolean get() = s.indexerUrl.isNotBlank()

    private fun request(path: String) = Request.Builder()
        .url(s.indexerUrl.trimEnd('/') + path)
        .header("X-Emby-Token", s.token)

    suspend fun search(query: String): List<IndexerItem> {
        if (!enabled || query.trim().length < 2) return emptyList()
        val url = (s.indexerUrl.trimEnd('/') + "/search").toHttpUrl().newBuilder()
            .addQueryParameter("q", query.trim()).build()
        val text = s.http.fetch(Request.Builder().url(url).header("X-Emby-Token", s.token).build())
        return AppJson.decodeFromString(IndexerSearch.serializer(), text).items
    }

    suspend fun request(item: IndexerItem, season: Int?): RequestCreated {
        val body = buildJsonObject {
            put("kind", item.kind)
            put("title", item.title)
            if (item.kind == "movie" && item.catalogYear != null) put("year", item.catalogYear)
            if (season != null) put("season", season)
        }.toString()
        val text = s.http.fetch(request("/request").post(body.toRequestBody(JSON_TYPE)).build())
        return AppJson.decodeFromString(RequestCreated.serializer(), text)
    }

    /** Pedidos deste usuário do Jellyfin (de qualquer aparelho), mais recentes primeiro. */
    suspend fun mine(): List<IndexerRequest> {
        val text = s.http.fetch(request("/mine").build())
        return AppJson.decodeFromString(IndexerMine.serializer(), text).items
    }

    suspend fun status(id: String): RequestStatus {
        val text = s.http.fetch(request("/status?id=$id").build())
        return AppJson.decodeFromString(RequestStatus.serializer(), text)
    }

    /**
     * Lista HLS do item servida pelo próprio indexador, para tocar sem passar pelo Jellyfin (que recusa os pedaços
     * reescritos pelo indexador). O token vai na URL porque o player não envia cabeçalhos; null sem indexador.
     */
    fun hlsUrl(itemId: String): String? {
        if (!enabled) return null
        return (s.indexerUrl.trimEnd('/') + "/hls/" + itemId.replace("-", "")).toHttpUrl().newBuilder()
            .addQueryParameter("t", s.token).build().toString()
    }

    /** Resposta de [directVideo]. */
    sealed class DirectVideo {
        /** Link do TorBox: o aparelho toca direto dele, sem o vídeo passar pelo servidor. */
        data class Link(val url: String) : DirectVideo()
        /** O item não é vídeo do TorBox (ou o indexador não conhece a rota): segue pelo Jellyfin. */
        object NotDirect : DirectVideo()
        /** O indexador não respondeu ou o TorBox não deu link agora: segue pelo Jellyfin. */
        object Failed : DirectVideo()
    }

    // Lê só o redirecionamento (o Location é o link do TorBox). O indexador pode levar alguns segundos para gerar o
    // link (mais se o item tiver saído da conta e voltar pelo hash); passou disso, o Jellyfin assume.
    private val noRedirect by lazy {
        s.http.newBuilder().followRedirects(false).followSslRedirects(false)
            .callTimeout(25, java.util.concurrent.TimeUnit.SECONDS).build()
    }

    /**
     * Link direto da fonte para vídeos do TorBox. fresh = o link anterior falhou neste aparelho: pede outro.
     * Nunca lança: qualquer falha vira [DirectVideo.Failed] ou [DirectVideo.NotDirect].
     */
    suspend fun directVideo(itemId: String, fresh: Boolean = false): DirectVideo {
        if (!enabled) return DirectVideo.NotDirect
        val url = runCatching {
            (s.indexerUrl.trimEnd('/') + "/video/" + itemId.replace("-", "")).toHttpUrl().newBuilder()
                .addQueryParameter("t", s.token)
                .apply { if (fresh) addQueryParameter("fresh", "1") }
                .build()
        }.getOrNull() ?: return DirectVideo.NotDirect
        return withContext(Dispatchers.IO) {
            runCatching {
                noRedirect.newCall(Request.Builder().url(url).build()).execute().use { r ->
                    val location = r.header("Location")
                    when {
                        r.code in 301..308 && location != null && location.startsWith("http") -> DirectVideo.Link(location)
                        r.code == 404 -> DirectVideo.NotDirect          // não é do TorBox, ou indexador sem a rota
                        else -> DirectVideo.Failed
                    }
                }
            }.getOrDefault(DirectVideo.Failed)
        }
    }

    /** Fontes do item para o botão Fontes do player. current: a entrada que este aparelho toca no lugar do TorBox. */
    suspend fun sources(itemId: String, current: String?): SourceList {
        if (!enabled) return SourceList()
        val url = (s.indexerUrl.trimEnd('/') + "/sources").toHttpUrl().newBuilder()
            .addQueryParameter("itemId", itemId.replace("-", ""))
            .apply { if (!current.isNullOrBlank()) addQueryParameter("current", current) }
            .build()
        val text = s.http.fetch(Request.Builder().url(url).header("X-Emby-Token", s.token).build())
        return AppJson.decodeFromString(SourceList.serializer(), text)
    }

    // O servidor testa a fonte escolhida antes de trocar (alguns segundos)
    private val slow by lazy { s.http.newBuilder().readTimeout(45, java.util.concurrent.TimeUnit.SECONDS).build() }

    /** Troca a fonte. Fonte que não responde: ApiException com a mensagem do servidor, e nada muda. */
    suspend fun useSource(itemId: String, id: String): SourceUse {
        val body = buildJsonObject {
            put("itemId", itemId.replace("-", ""))
            put("id", id)
        }.toString()
        val text = slow.fetch(request("/source/use").post(body.toRequestBody(JSON_TYPE)).build())
        return AppJson.decodeFromString(SourceUse.serializer(), text)
    }

    /** Endereço para tocar uma entrada da lista no lugar do vídeo do TorBox (lista HLS ou redirecionamento). */
    fun entryUrl(itemId: String, entry: String): String =
        (s.indexerUrl.trimEnd('/') + "/video/" + itemId.replace("-", "")).toHttpUrl().newBuilder()
            .addQueryParameter("t", s.token).addQueryParameter("entry", entry).build().toString()

    /** A fonte atual não tocou neste aparelho: pede ao indexador que troque por outra do mesmo conteúdo. */
    suspend fun nextSource(itemId: String, codecs: List<String>): SourceSwitch {
        val body = buildJsonObject {
            put("itemId", itemId)
            putJsonArray("codecs") { codecs.forEach { add(it) } }
        }.toString()
        val text = s.http.fetch(request("/source/next").post(body.toRequestBody(JSON_TYPE)).build())
        return AppJson.decodeFromString(SourceSwitch.serializer(), text)
    }

    /** Nenhuma outra fonte tocou: volta para a original. */
    suspend fun restoreSource(itemId: String) {
        val body = buildJsonObject { put("itemId", itemId) }.toString()
        s.http.fetch(request("/source/restore").post(body.toRequestBody(JSON_TYPE)).build())
    }

    /** Capa servida pelo indexador (caminho relativo "art/<hash>.jpg"). */
    fun art(path: String?): String? = path?.let { s.indexerUrl.trimEnd('/') + "/" + it }
}
