package com.pecbox.streambox.player

import android.app.AlertDialog
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.graphics.Typeface
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import android.app.UiModeManager
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import com.pecbox.streambox.App
import com.pecbox.streambox.R
import com.pecbox.streambox.data.SubtitleStyle
import com.pecbox.streambox.data.MediaSource
import com.pecbox.streambox.data.PlaybackInfo
import com.pecbox.streambox.data.MediaStream
import com.pecbox.streambox.data.Item
import com.pecbox.streambox.data.MediaSegment
import com.pecbox.streambox.data.TrackChoice
import com.pecbox.streambox.data.SourceOption
import com.pecbox.streambox.data.SourceUse
import com.pecbox.streambox.data.IndexerApi
import android.content.Intent
import android.media.AudioManager
import com.pecbox.streambox.data.friendly
import kotlinx.coroutines.delay
import android.view.FocusFinder
import android.widget.HorizontalScrollView
import coil.imageLoader
import coil.request.Disposable
import coil.request.ImageRequest
import com.pecbox.streambox.data.Notice
import com.pecbox.streambox.ui.Notices
import com.pecbox.streambox.ui.PlaybackEvents
import com.pecbox.streambox.ui.Watched
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import java.util.UUID

/**
 * Player nativo (Media3/ExoPlayer).
 *  - Filmes/séries do Jellyfin: arquivo original; se o aparelho não suportar, HLS convertido no servidor.
 *  - Botões Legendas / Áudio / Qualidade (também pelo botão Menu do controle remoto).
 *  - Canais ao vivo do Jellyfin ou de uma lista M3U externa.
 */
@OptIn(UnstableApi::class)
class PlayerActivity : ComponentActivity() {

    companion object {
        const val EXTRA_ID = "id"
        private const val SYNC_IDLE_MS = 6_000L   // a barra de sincronia some sozinha depois disso
        const val EXTRA_TITLE = "title"
        const val EXTRA_START_TICKS = "start"
        const val EXTRA_URL = "url"          // canal de lista M3U externa
        const val EXTRA_JF_LIVE = "jf_live"  // canal ao vivo do Jellyfin
        const val EXTRA_UA = "ua"            // cabeçalhos exigidos pelo canal (lista M3U)
        const val EXTRA_REFERER = "referer"
        private const val EXTRA_CONTINUE = "continue"  // episódio aberto pelo player anterior (não zera o tempo parado)
        const val EXTRA_BACKDROP = "backdrop" // fundo e logo da tela de carregamento (já conhecidos por quem abriu)
        const val EXTRA_LOGO = "logo"
        private const val BACKGROUND_LIMIT_MS = 10 * 60_000L  // fora da tela por 10 min: encerra a reprodução
        private const val IDLE_LIMIT_MS = 2 * 60 * 60_000L  // sem tocar no controle por 2 h: pergunta se ainda está assistindo
        private const val IDLE_ANSWER_MS = 60_000L          // tempo para responder antes de encerrar
        /** Último toque no controle (vale entre episódios, que abrem um player novo). */
        private var lastInteractionAt = 0L
        private const val TICKS_PER_MS = 10_000L
        private const val EXIT_WINDOW_MS = 3_000L   // TV ao vivo: tempo para o segundo Voltar

        /** (rótulo, bitrate máximo, altura máxima). bitrate 0 = original. */
        val QUALITIES = listOf(
            Triple("Original (sem conversão)", 0, null),
            Triple("1080p · 10 Mbps", 10_000_000, 1080),
            Triple("720p · 4 Mbps", 4_000_000, 720),
            Triple("480p · 1,5 Mbps", 1_500_000, 480),
            Triple("360p · 700 kbps", 700_000, 360),
        )

        /** Novas tentativas no mesmo endereço, após falha de rede, antes de recorrer à conversão. */
        private const val MAX_NETWORK_RETRIES = 3

        /** Outras fontes pedidas ao indexador em uma reprodução, antes de recorrer à conversão. */
        private const val MAX_SOURCE_SWAPS = 3
        private const val SOURCE_SWAP_TIMEOUT_MS = 16_000L
        private const val ENTRY_SWAP_TIMEOUT_MS = 35_000L   // o servidor testa cada entrada (até ~10 s)
        private const val ENTRY_TESTS_PER_SWAP = 3

        /** Reprodução direta que não começa nesse tempo conta como falha (o aparelho pode travar sem acusar erro). */
        private const val START_TIMEOUT_MS = 20_000L

        /** Vídeo do TorBox: era 40 s; com as listas como alternativa, esperar tanto só atrasa a troca. */
        private const val TORBOX_START_TIMEOUT_MS = 20_000L

        /** O aparelho recusou o certificado do TorBox (Android antigo): o resto da sessão do app vai pelo Jellyfin. */
        @Volatile private var directTlsFailed = false

        /** Nomes usados pelo indexador para os codecs de vídeo que o aparelho recusou. */
        private val INDEXER_CODECS = mapOf(
            "video/avc" to "h264", "video/hevc" to "hevc", "video/av01" to "av1", "video/x-vnd.on2.vp9" to "vp9",
            "video/x-vnd.on2.vp8" to "vp8", "video/mp4v-es" to "mpeg4", "video/mpeg2" to "mpeg2", "video/wvc1" to "vc1",
        )

        // Limites da conversão em "Original": o alvo acompanha o bitrate do arquivo
        private const val CONVERSION_MIN_BITRATE = 12_000_000   // o codificador de GPU antiga quadricula com menos
        private const val CONVERSION_DEFAULT_BITRATE = 20_000_000
        private const val CONVERSION_MAX_BITRATE = 40_000_000
    }

    private val session get() = App.session
    private val jf get() = session.jellyfin

    private var player: ExoPlayer? = null
    private lateinit var view: PlayerView
    private lateinit var optionsBar: LinearLayout

    private var itemId: String? = null
    private var externalUrl: String? = null
    private var jfLive = false
    private val isLive get() = externalUrl != null || jfLive
    private var title = ""

    private var method = "DirectStream"
    private var triedHls = false
    private var hlsCopy = false              // a conversão atual só reembala o vídeo (HEVC copiado)
    private var copyFailed = false           // a reembalagem não tocou: a próxima conversão recodifica
    private var sourceSwaps = 0
    private var swappingSource = false
    private var sourceSwapped = false          // o indexador trocou a fonte nesta reprodução
    private var networkRetries = 0
    private var started = false
    private var reconnects = 0                 // TV ao vivo: tentativas seguidas de reconexão
    private val stallTask = Runnable { if (isLive && player?.playbackState == Player.STATE_BUFFERING) reconnect("O canal parou de responder") }
    private var loadReady = false              // o endereço carregado por último já começou a tocar
    private var loadStartedAt = 0L             // SystemClock.elapsedRealtime() do último load()
    private val startTimeout: Runnable = object : Runnable {
        override fun run() {
            if (loadReady || isLive || currentIsHls) return
            // as informações da fonte chegam depois do início: só então se sabe se é do TorBox
            val limit = if (playingTorboxLink || (torboxEntry == null && isTorBoxSource(source))) TORBOX_START_TIMEOUT_MS else START_TIMEOUT_MS
            val waited = SystemClock.elapsedRealtime() - loadStartedAt
            if (waited < limit) handler.postDelayed(this, limit - waited) else tryOtherSource()
        }
    }
    private var verticalMode = false           // botão "Vertical": retrato + vídeo ampliado
    private var lastVideoSize: VideoSize? = null
    private val isTvDevice by lazy {
        (getSystemService(UI_MODE_SERVICE) as UiModeManager).currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    }
    private var userPaused = false             // pausa pedida pelo usuário: a única que o ao vivo respeita
    private var inBackground = false           // app fora da tela (Fire TV desligado, botão Home…)
    private var backgroundAt = 0L              // quando saiu da tela (elapsedRealtime, conta o sono)
    private val backgroundLimit = Runnable { if (inBackground) finish() }   // finish → release → "Stopped"
    /** Há uma reprodução anunciada ao Jellyfin que recebe progresso periódico. */
    private val reportsProgress get() = (started && !isLive) || liveReported != null

    // "Você ainda está assistindo?" depois de muito tempo sem tocar no controle
    private lateinit var stillCard: LinearLayout
    private lateinit var stillCountdown: TextView
    private lateinit var stillYes: TextView
    private lateinit var stillExit: TextView
    private var stillDeadline = 0L
    private var stillSel = 0
    private val stillOpen get() = ::stillCard.isInitialized && stillCard.visibility == View.VISIBLE
    private val idleTask = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            if (stillOpen) {
                val left = ((stillDeadline - now + 999) / 1000).coerceAtLeast(0)
                stillCountdown.text = "Se ninguém responder, a reprodução será encerrada em $left s."
                if (left <= 0) { stopForIdle(); return }
            } else if (!inBackground && now - lastInteractionAt >= IDLE_LIMIT_MS) {
                showStillWatching()
            }
            handler.postDelayed(this, 1000)
        }
    }
    private var reconnectPending = false
    private var lastPos = -1L
    private var frozenMs = 0L

    /* Ao vivo: o vídeo não pode ficar parado sem o usuário pedir.
       - pausou sozinho → volta a tocar;
       - ficou parado (sem avançar) por ~20 s → reconecta a fonte. */
    private val liveWatchdog = object : Runnable {
        override fun run() {
            val p = player ?: return
            if (isLive && !userPaused && !reconnectPending && !inBackground) {
                if (!p.playWhenReady) p.playWhenReady = true
                if (p.playbackState == Player.STATE_IDLE) { p.prepare() }
                val pos = p.currentPosition
                frozenMs = if (pos == lastPos && !p.isPlaying) frozenMs + 2000 else 0
                lastPos = pos
                if (frozenMs >= 20_000) { frozenMs = 0; reconnect("O canal parou de responder") }
            } else frozenMs = 0
            handler.postDelayed(this, 2000)
        }
    }
    private var quality = 0                 // índice em QUALITIES
    private var currentUrl = ""
    private var currentIsHls = false            // tocando a conversão do servidor
    // A fonte é HLS, mas o endereço direto (/Videos/…/stream) não termina em .m3u8: o ExoPlayer decide o formato
    // pelo endereço e só reconhece a lista se for avisado. Sem isso a reprodução direta falha e cai na conversão.
    private var currentDirectHls = false        // reprodução direta avisando o ExoPlayer que é HLS
    private var currentIndexerHls = false       // essa reprodução HLS direta vem do indexador, não do Jellyfin
    private var sourceIsHls = false             // a fonte atual é HLS (PlaybackInfo ou erro de formato)
    private var triedDirectHls = false
    private var source: MediaSource? = null // faixas do Jellyfin (legendas, áudio)
    private var analysis: Deferred<MediaSource?>? = null   // PlaybackInfo em andamento
    // Vídeo do TorBox tocado direto do link dele (o vídeo não passa pelo servidor). null = pelo Jellyfin.
    private var torboxLink: String? = null
    private var playingTorboxLink = false       // o endereço carregado agora é o link do TorBox
    private var torboxRenewed = false           // já pediu link novo desde o último início bem-sucedido
    // Entrada da lista tocando no lugar do TorBox (escolhida no botão Fontes; vale só para esta reprodução)
    private var torboxEntry: String? = null
    private var torboxEntryHls = false
    private val triedEntries = mutableSetOf<String>()   // entradas que já falharam (ou foram testadas) nesta reprodução
    private var liveStreamId: String? = null
    private var liveTune = 0                       // muda a cada sintonia: identifica respostas atrasadas
    private var liveReported: String? = null       // canal do Jellyfin informado como "em reprodução"
    private var externalSub: MediaStream? = null // legenda do Jellyfin carregada como arquivo VTT
    private var audioIndex: Int? = null
    private var savedSub: TrackChoice? = null // legenda lembrada de episódios anteriores
    private var subPicked = false                // o usuário já escolheu aqui: vale mais que a lembrada
    private var subRestored = false              // já aplicada às faixas da fonte atual
    private var savedAudio: TrackChoice? = null  // áudio lembrado (ou o idioma preferido)
    private var audioPicked = false
    private var audioRestored = false

    // Logo (série/filme/canal) no canto superior esquerdo
    private lateinit var logoView: ImageView
    private var logoUrl: String? = null
    private var logoRequest: Disposable? = null
    private var controlsVisible = false
    private var logoPeek = false
    private val endLogoPeek = Runnable { logoPeek = false; updateLogo() }
    // Muda a cada nova conversão pedida com a outra já tocando: o Jellyfin nomeia os pedaços pela sessão, não pela
    // faixa, e com o mesmo nome devolve os pedaços já prontos da faixa antiga.
    private var playSession = newPlaySession()
    private val handler = Handler(Looper.getMainLooper())

    // Abertura / créditos / próximo episódio
    private var current: Item? = null
    private var segments: List<MediaSegment> = emptyList()
    private var next: Item? = null
    private var nextDismissed = false
    private var nextDeadline = 0L          // quando o próximo episódio começa sozinho (0 = cartão fechado)
    private var activeSkip: MediaSegment? = null
    private lateinit var skipButton: TextView
    private lateinit var nextCard: LinearLayout
    private lateinit var nextTitle: TextView
    private lateinit var nextCountdown: TextView
    private lateinit var nextPlay: TextView
    private lateinit var nextCancel: TextView
    private var overlaySel = 0             // botão destacado no cartão (controle remoto)

    // Episódios da série: anterior / próximo e a lista que abre com ↓ abaixo dos controles
    private var episodes: List<Item> = emptyList()
    private var prevEp: Item? = null
    private lateinit var episodesPanel: LinearLayout
    private lateinit var episodesTitle: TextView
    private lateinit var episodesRow: LinearLayout
    private lateinit var seekOsd: PlayerOsd
    private lateinit var cover: LoadingCover
    private lateinit var outlineSubs: OutlineSubtitles
    private var endedNaturally = false     // chegou ao fim do vídeo (para marcar como assistido)
    private var seekTarget = -1L           // posição acumulada enquanto o usuário aperta ←/→
    private var seekOrigin = 0L            // onde estava ao começar a apertar (para mostrar +30 s)
    private lateinit var http: DefaultHttpDataSource.Factory

    // TV ao vivo com cara de TV a cabo
    private var chIndex = -1               // canal atual na LiveQueue
    private var lastChIndex = -1           // canal anterior (Voltar alterna)
    private var pendingIndex = -1          // zapping: canal escolhido, sintoniza ao parar de apertar
    private var numberBuf = ""
    private var lastBackAt = 0L
    private lateinit var infoBar: LinearLayout
    private lateinit var infoNum: TextView
    private lateinit var infoLogo: ImageView
    private lateinit var infoName: TextView
    private lateinit var infoNow: TextView
    private lateinit var infoProg: android.widget.ProgressBar
    private lateinit var infoNext: TextView
    private lateinit var infoClock: TextView
    private lateinit var sidePanel: LinearLayout
    private lateinit var sideGroup: TextView
    private lateinit var sideList: LinearLayout
    private lateinit var sideScroll: android.widget.ScrollView
    private var groups: List<String> = emptyList()
    private var groupIdx = 0
    private lateinit var exitHint: TextView
    private val hideExitHint = Runnable { if (::exitHint.isInitialized) exitHint.visibility = View.GONE }
    private lateinit var noticeOsd: TextView
    private val hideNotice = Runnable { if (::noticeOsd.isInitialized) noticeOsd.visibility = View.GONE }
    private val noticeSink: (Notice) -> Unit = { showNotice(it) }
    private val hideInfo = Runnable { if (::infoBar.isInitialized) infoBar.visibility = View.GONE }
    private val tuneTask = Runnable { if (pendingIndex >= 0) tuneTo(pendingIndex) }
    private val numberTask = Runnable { tuneNumber() }
    private val seekCommit = Runnable { seekTarget = -1L }
    private val hideOsd = Runnable {
        if (!::seekOsd.isInitialized) return@Runnable
        // Pausado: o aviso volta a mostrar "Pausado" em vez de sumir
        if (!isLive && player?.playWhenReady == false) showPauseOsd(true) else seekOsd.hide()
    }

    private val segmentTask = object : Runnable {
        override fun run() {
            updateOverlays()
            handler.postDelayed(this, 400)
        }
    }

    private val progressTask = object : Runnable {
        override fun run() {
            report { id, ticks, paused -> jf.reportProgress(id, ticks, paused, method, playSession) }
            handler.postDelayed(this, 10_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        itemId = intent.getStringExtra(EXTRA_ID)
        externalUrl = intent.getStringExtra(EXTRA_URL)
        jfLive = intent.getBooleanExtra(EXTRA_JF_LIVE, false)
        title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        if (itemId == null && externalUrl == null) { finish(); return }
        // Aberto pelo usuário: começa a contar agora. Próximo episódio automático: continua a contagem.
        if (!intent.getBooleanExtra(EXTRA_CONTINUE, false) || lastInteractionAt == 0L) lastInteractionAt = SystemClock.elapsedRealtime()

        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).let {
            it.hide(WindowInsetsCompat.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        view = PlayerView(this).apply {
            keepScreenOn = true
            setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
            setShowNextButton(false)
            setShowPreviousButton(false)
            controllerShowTimeoutMs = 5000
            // Pausar não abre a barra sozinho: assim OK pausa com um clique e ←/→ continuam avançando/recuando
            controllerAutoShow = false
            setShowSubtitleButton(false) // usamos o nosso botão de legendas
        }
        applySubtitleStyle()
        optionsBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
        }
        cover = LoadingCover(this).apply {
            onGone = { if (!isLive) view.setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS) }
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(cover, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(
                optionsBar,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END)
                    .apply { bottomMargin = dp(64); marginEnd = dp(12) }
            )
        }
        buildOverlays(root)
        buildStillWatching(root)
        setContentView(root)
        handler.postDelayed(idleTask, 1000)
        installControls()

        // HTTP com User-Agent e redirecionamento http↔https (comum em listas IPTV)
        http = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(30_000)
        applyHeaders(intent.getStringExtra(EXTRA_UA), intent.getStringExtra(EXTRA_REFERER))
        SubtitleSync.set(0)      // cada vídeo começa com a legenda no tempo original
        val renderers = SubtitleSync.Renderers(this)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        val exo = ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(DefaultDataSource.Factory(this, http)).apply {
                    // ao vivo: insiste mais antes de considerar a lista/pedaço perdido
                    if (isLive) setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(8))
                }
            )
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
                true
            )
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(30_000)
            .build()
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setPreferredTextLanguage(session.subtitleLang.take(2))
            .setPreferredAudioLanguage(session.audioLang)
            .build()
        exo.addListener(listener)
        player = exo
        view.player = EpisodePlayer(exo)
        if (isLive) {
            handler.postDelayed(liveWatchdog, 2000)
            chIndex = LiveQueue.entries.indexOfFirst { (externalUrl != null && it.url == externalUrl) || (jfLive && it.jfId == itemId) }
            LiveQueue.entries.getOrNull(chIndex)?.let { LiveQueue.saveLast(this, it) }
            handler.postDelayed({ showInfo() }, 600)
        }

        when {
            externalUrl != null -> load(externalUrl!!, 0, hls = externalUrl!!.contains(".m3u8"))
            jfLive -> startJellyfinLive()
            else -> startVod()
        }
    }

    /* ---------------------------- início ---------------------------- */

    private fun startVod() {
        val id = itemId ?: return
        showCover(intent.getStringExtra(EXTRA_BACKDROP), intent.getStringExtra(EXTRA_LOGO))
        val startMs = intent.getLongExtra(EXTRA_START_TICKS, 0L) / TICKS_PER_MS
        val pref = session.maxBitrate
        quality = QUALITIES.indexOfFirst { it.second == pref }.coerceAtLeast(0)
        val direct = quality == 0
        if (!direct) method = "Transcode"
        else if (!session.indexer.enabled || directTlsFailed) load(jf.directStreamUrl(id), startMs, hls = false)
        else lifecycleScope.launch {
            // Vídeo do TorBox: o indexador devolve o link e o aparelho baixa direto dele. Qualquer outra resposta
            // (não é do TorBox, indexador fora, TorBox sem link) segue pelo Jellyfin, como antes.
            val r = session.indexer.directVideo(id)
            if (r is IndexerApi.DirectVideo.Link) torboxLink = r.url
            // a lista HLS do indexador já pode ter sido aberta enquanto isso (fonte HLS): não passa por cima
            if (!triedDirectHls && !triedHls && !swappingSource) {
                method = if (torboxLink != null) "DirectPlay" else "DirectStream"
                load(directUrl(id), startMs, hls = false)
            }
        }
        // Faixas e legendas em segundo plano (não atrasa o início da reprodução direta)
        lifecycleScope.launch {
            source = analyze(id).await()
            if (isHlsSource(source)) sourceIsHls = true
            // Fonte HLS: troca já pela lista do indexador, sem esperar o erro do arquivo aberto como vídeo comum
            if (direct && sourceIsHls && !loadReady && !currentDirectHls && !triedDirectHls && !triedHls && !swappingSource) {
                triedDirectHls = true
                load(directHlsUrl(id), startMs, hls = false, m3u8 = true)
            }
            if (!direct) {
                if (!ensureAnalyzed(id)) return@launch sourceUnavailable()
                load(conversionUrl(id), startMs, hls = true)
            }
            restoreTracks()
        }
        // Abertura, créditos e próximo episódio (também em segundo plano)
        lifecycleScope.launch {
            val item = runCatching { jf.item(id) }.getOrNull() ?: return@launch
            current = item
            if (!isTvDevice && session.verticalVideo(item.seriesId ?: item.id)) {
                verticalMode = true
                applyVertical()
            }
            setLogo(jf.logoImage(item))
            showCover(jf.backdropImage(item, 1280), jf.logoImage(item, 840))
            if (!subPicked) savedSub = session.trackChoice("sub", item.seriesId)
            if (!audioPicked) savedAudio = session.trackChoice("audio", item.seriesId) ?: TrackChoice(language = session.audioLang)
            restoreTracks()
            segments = runCatching { jf.mediaSegments(id, item.runTimeTicks, item.chapters) }.getOrDefault(emptyList())
            val sid = item.seriesId
            if (item.isEpisode && sid != null) {
                episodes = runCatching { jf.seriesEpisodes(sid) }.getOrDefault(emptyList())
                val idx = episodes.indexOfFirst { it.id == item.id }
                if (idx >= 0) {
                    prevEp = episodes.getOrNull(idx - 1)
                    next = episodes.getOrNull(idx + 1)
                } else {
                    next = runCatching { jf.nextEpisode(item) }.getOrNull()
                }
                buildEpisodesPanel(item)
            }
            // mostra/ativa ⏮ e ⏭ nos controles
            view.setShowPreviousButton(prevEp != null)
            view.setShowNextButton(next != null)
            handler.removeCallbacks(segmentTask)
            handler.post(segmentTask)
        }
    }

    private fun startJellyfinLive() {
        val id = itemId ?: return
        val tune = ++liveTune
        // Fora do ciclo da tela: mesmo que o usuário saia, a resposta precisa chegar para fechar o tuner
        App.scope.launch {
            val opened = runCatching { jf.playbackInfo(id, live = true) }
            withContext(Dispatchers.Main) { onLiveOpened(id, tune, opened) }
        }
    }

    private fun onLiveOpened(id: String, tune: Int, opened: Result<PlaybackInfo>) {
        if (tune != liveTune) {     // já trocou de canal ou saiu: cada abertura soma um consumidor no Jellyfin
            opened.getOrNull()?.sources?.firstOrNull()?.liveStreamId?.let(::closeLive)
            return
        }
        try {
            val src = opened.getOrThrow().sources.firstOrNull() ?: throw IllegalStateException("Canal sem fonte")
            source = src
            liveStreamId = src.liveStreamId
            val transcode = src.transcodingUrl
            val path = src.path
            method = if (transcode != null) "Transcode" else "DirectStream"
            when {
                transcode != null -> load(jf.absolute(transcode), 0, hls = true)
                src.isRemote && path != null && path.startsWith("http") -> load(path, 0, hls = path.contains(".m3u8"))
                else -> load(jf.directStreamUrl(id), 0, hls = false)
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Canal indisponível: ${e.friendly()}", Toast.LENGTH_LONG).show()
            if (LiveQueue.entries.size < 2) finish()     // com outros canais, fica para o usuário trocar
        }
    }

    private fun closeLive(live: String) {
        App.scope.launch { runCatching { jf.closeLiveStream(live) } }
    }

    /** Informa o canal ao Jellyfin; sem isso, quem assiste ao vivo não aparece nas Sessões. */
    private fun reportLiveStart() {
        val id = itemId ?: return
        if (!jfLive || liveReported == id) return
        liveReported = id
        report { reported, ticks, _ -> jf.reportStart(reported, ticks, method, playSession) }
        handler.removeCallbacks(progressTask)
        handler.postDelayed(progressTask, 10_000)
    }

    private fun reportLiveStop() {
        val id = liveReported ?: return
        liveReported = null
        handler.removeCallbacks(progressTask)
        val playMethod = method
        App.scope.launch { runCatching { jf.reportStopped(id, 0L, playMethod, playSession) } }
    }

    private fun load(url: String, positionMs: Long, hls: Boolean, m3u8: Boolean = hls) {
        val p = player ?: return
        subRestored = false      // faixas novas: legenda e áudio lembrados precisam ser aplicados de novo
        audioRestored = false
        networkRetries = 0
        currentUrl = url
        currentIsHls = hls
        playingTorboxLink = torboxLink != null && url == torboxLink
        currentDirectHls = m3u8 && !hls
        currentIndexerHls = currentDirectHls && session.indexer.enabled && url.startsWith(session.indexerUrl.trimEnd('/') + "/hls/")
        loadReady = false
        loadStartedAt = SystemClock.elapsedRealtime()
        handler.removeCallbacks(startTimeout)
        if (!hls && !isLive) handler.postDelayed(startTimeout, START_TIMEOUT_MS)
        val builder = MediaItem.Builder()
            .setUri(url)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(title).build())
        if (hls || m3u8) builder.setMimeType(MimeTypes.APPLICATION_M3U8)
        val sub = externalSub
        val id = itemId
        val src = source
        if (sub != null && id != null && src != null) {
            builder.setSubtitleConfigurations(
                listOf(
                    MediaItem.SubtitleConfiguration.Builder(Uri.parse(jf.subtitleUrl(id, src.id, sub.index)))
                        .setMimeType(MimeTypes.TEXT_VTT)
                        .setLanguage(sub.language)
                        .setLabel(sub.label)
                        .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                        .build()
                )
            )
        }
        p.setMediaItem(builder.build(), positionMs)
        p.prepare()
        p.playWhenReady = true
    }

    /** Recarrega a mesma mídia (troca de qualidade/legenda) mantendo a posição. */
    private fun reload() {
        val id = itemId ?: return
        val pos = player?.currentPosition ?: 0
        if (QUALITIES[quality].second == 0 && !triedHls) {
            val entry = torboxEntry
            if (entry != null) {
                method = "DirectPlay"
                load(session.indexer.entryUrl(id, entry), pos, hls = false, m3u8 = torboxEntryHls)
                return
            }
            method = if (torboxLink != null && !sourceIsHls) "DirectPlay" else "DirectStream"
            load(if (sourceIsHls) directHlsUrl(id) else directUrl(id), pos, hls = false, m3u8 = sourceIsHls)
        } else {
            method = "Transcode"
            lifecycleScope.launch {
                if (!ensureAnalyzed(id)) return@launch sourceUnavailable()
                load(conversionUrl(id), pos, hls = true)
            }
        }
    }

    /**
     * O Jellyfin só analisa um .strm durante o PlaybackInfo. Conversão pedida antes disso sai sem codec definido
     * e sem aceleração de hardware, ocupando a CPU inteira do servidor.
     */
    private suspend fun ensureAnalyzed(id: String): Boolean {
        if (!source?.streams.isNullOrEmpty()) return true
        analysis?.takeIf { it.isActive }?.await()?.let { source = it }     // a do início ainda pode chegar
        // O Jellyfin segue analisando depois que o pedido expira e guarda o resultado: a nova tentativa costuma vir rápido
        repeat(2) { if (source?.streams.isNullOrEmpty()) source = analyze(id).await() ?: source }
        return !source?.streams.isNullOrEmpty()
    }

    private fun analyze(id: String): Deferred<MediaSource?> =
        lifecycleScope.async { runCatching { jf.playbackInfo(id).sources.firstOrNull() }.getOrNull() }.also { analysis = it }

    /** Sem a análise a conversão sai às cegas (vídeo recodificado no processador do servidor): melhor não pedir. */
    private fun sourceUnavailable() {
        Toast.makeText(this, "O servidor não conseguiu abrir este vídeo agora. Tente de novo em instantes.", Toast.LENGTH_LONG).show()
        finish()
    }

    /** Endereço da conversão na qualidade escolhida; em "Original", o mais fiel possível ao arquivo. */
    private fun conversionUrl(id: String): String {
        if (currentIsHls) {
            // Troca de áudio ou de qualidade durante a conversão: a reembalagem termina o episódio em segundos, e
            // com a mesma sessão o Jellyfin continuaria servindo os pedaços prontos com a faixa antiga.
            val old = playSession
            playSession = newPlaySession()
            App.scope.launch { runCatching { jf.stopEncoding(old) } }
        }
        if (audioIndex == null) audioIndex = preferredAudioIndex()
        val q = QUALITIES[quality]
        hlsCopy = q.second == 0 && !copyFailed && canCopyVideo()
        return if (q.second != 0) jf.hlsUrl(id, playSession, q.second, q.third, audioIndex)
        else jf.hlsUrl(id, playSession, originalBitrate(), audioIndex = audioIndex, maxAudioChannels = conversionChannels(),
            copyVideo = hlsCopy)
    }

    /**
     * O aparelho decodifica o vídeo do arquivo (ex.: HEVC no Fire TV): a conversão só reembala o vídeo, sem perder
     * qualidade nem ocupar o servidor. O que não tocou direto costuma ser o áudio (Opus, várias faixas) ou a legenda.
     */
    private fun canCopyVideo(): Boolean {
        val video = source?.streams?.firstOrNull { it.type == "Video" } ?: return false
        return DeviceCodecs.canDecode(video.codec, video.bitDepth)
    }

    /** A reembalagem (vídeo copiado) não tocou: pede a conversão completa, recodificando o vídeo. */
    private fun retryWithoutCopy(): Boolean {
        val p = player ?: return false
        val id = itemId ?: return false
        if (!currentIsHls || !hlsCopy || copyFailed) return false
        copyFailed = true
        val pos = p.currentPosition.coerceAtLeast(intent.getLongExtra(EXTRA_START_TICKS, 0L) / TICKS_PER_MS)
        p.stop()
        load(conversionUrl(id), pos, hls = true)
        return true
    }

    /** Bitrate da conversão em "Original". H.264 precisa de mais bits que HEVC/AV1/VP9 para a mesma imagem. */
    private fun originalBitrate(): Int {
        val src = source
        val bits = src?.bitrate ?: 0
        if (bits <= 0) return if ((src?.videoHeight ?: 0) > 1080) CONVERSION_MAX_BITRATE else CONVERSION_DEFAULT_BITRATE
        val codec = src?.streams?.firstOrNull { it.type == "Video" }?.codec?.lowercase()
        // Recodificar com a GPU do servidor (Intel antiga) pede folga: com 1,5x a imagem quadriculava
        val factor = if (codec == "h264" || codec == "avc") 1.5 else 2.5
        // nunca abaixo do original: o Jellyfin só copia o vídeo (HEVC reembalado) se o bitrate pedido couber
        return maxOf((bits * factor).toInt().coerceIn(CONVERSION_MIN_BITRATE, CONVERSION_MAX_BITRATE), bits + 500_000)
    }

    /** Mantém o 5.1 quando a faixa tem e a saída de áudio do aparelho aceita. */
    private fun conversionChannels(): Int {
        val streams = source?.streams?.filter { it.type == "Audio" }.orEmpty()
        val audio = streams.firstOrNull { it.index == audioIndex } ?: streams.firstOrNull { it.isDefault } ?: streams.firstOrNull()
        val channels = audio?.channels ?: 2
        val surround = getSystemService(AudioManager::class.java)
            .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .any { device -> device.channelCounts.any { it >= 6 } }
        return if (channels > 2 && surround) minOf(channels, 6) else 2
    }

    /**
     * A fonte não tocou neste aparelho: pede outra ao indexador e repete a reprodução direta, do mesmo ponto.
     * O servidor só converte quando não há outra. Devolve false se não há para onde recorrer.
     */
    private fun tryOtherSource(codecs: List<String> = emptyList(), orElse: ((Long) -> Unit)? = null): Boolean {
        val p = player ?: return false
        val id = itemId ?: return false
        if (triedHls || currentIsHls || isLive) return false
        if (swappingSource) return true
        if (!session.indexer.enabled || sourceSwaps >= MAX_SOURCE_SWAPS) return fallbackToConversion()
        swappingSource = true
        sourceSwaps++
        val pos = p.currentPosition.coerceAtLeast(intent.getLongExtra(EXTRA_START_TICKS, 0L) / TICKS_PER_MS)
        Toast.makeText(this, "Procurando outra fonte…", Toast.LENGTH_SHORT).show()
        p.stop()
        lifecycleScope.launch {
            // Vídeo do TorBox: o indexador não troca sozinho (só itens das listas); nem pergunta, vai direto às entradas
            val torboxItem = torboxEntry != null || torboxLink != null || isTorBoxSource(source)
            val result = if (torboxItem) null else withTimeoutOrNull(SOURCE_SWAP_TIMEOUT_MS) {
                runCatching { session.indexer.nextSource(id, codecs) }.getOrNull()
            }
            if (result?.switched != true) {
                val entry = if (torboxItem || result?.reason == "not_managed")
                    withTimeoutOrNull(ENTRY_SWAP_TIMEOUT_MS) { nextTorboxEntry(id) } else null
                swappingSource = false
                if (player == null) return@launch
                if (entry?.entry != null) {
                    playEntry(id, entry.entry, entry.hls, pos)
                    Toast.makeText(this@PlayerActivity, "Tocando de outra fonte.", Toast.LENGTH_SHORT).show()
                } else if (orElse != null) orElse(pos) else fallbackToConversion()
                return@launch
            }
            swappingSource = false
            sourceSwapped = true
            source = null
            sourceIsHls = false          // fonte nova: o formato é descoberto de novo
            triedDirectHls = false
            method = "DirectStream"
            load(jf.directStreamUrl(id), pos, hls = false)
            source = runCatching { jf.playbackInfo(id).sources.firstOrNull() }.getOrNull()
            restoreTracks()
        }
        return true
    }

    /**
     * Vídeo do TorBox que não tocou: testa as entradas das listas com o mesmo episódio (ou filme), na ordem do botão
     * Fontes (dubladas antes, mais leves antes). O servidor confere cada uma antes de aceitar. Não troca áudio em
     * português por legendado. null se nenhuma responder: aí sim, conversão.
     */
    private suspend fun nextTorboxEntry(id: String): SourceUse? {
        val list = runCatching { session.indexer.sources(id, torboxEntry) }.getOrNull() ?: return null
        if (list.kind != "torbox") return null
        torboxEntry?.let(triedEntries::add)
        val original = list.options.firstOrNull { it.id == "torbox" }?.language
        val keepAudio = original == "Dublado" || original == "Dual áudio"
        val candidates = list.options.filter {
            it.id != "torbox" && !it.current && it.id !in triedEntries && !(keepAudio && it.language == "Legendado")
        }
        for (o in candidates.take(ENTRY_TESTS_PER_SWAP)) {
            triedEntries += o.id
            val r = runCatching { session.indexer.useSource(id, o.id) }.getOrNull() ?: continue
            if (r.reload == "entry" && r.entry != null) return r
        }
        return null
    }

    /** Toca uma entrada da lista no lugar do vídeo do TorBox (vale só para esta reprodução). */
    private fun playEntry(id: String, entry: String, hls: Boolean, pos: Long) {
        torboxEntry = entry
        torboxEntryHls = hls
        method = "DirectPlay"
        load(session.indexer.entryUrl(id, entry), pos, hls = false, m3u8 = hls)
    }

    /** Passa a tocar pela conversão do servidor, do mesmo ponto. Devolve false se não há para onde recorrer. */
    private fun fallbackToConversion(): Boolean {
        val p = player ?: return false
        val id = itemId ?: return false
        if (triedHls || currentIsHls || isLive) return false
        triedHls = true
        method = "Transcode"
        val pos = p.currentPosition.coerceAtLeast(intent.getLongExtra(EXTRA_START_TICKS, 0L) / TICKS_PER_MS)
        Toast.makeText(this, "Convertendo no servidor…", Toast.LENGTH_SHORT).show()
        p.stop()
        lifecycleScope.launch {
            if (sourceSwapped) {
                sourceSwapped = false
                source = null
                runCatching { session.indexer.restoreSource(id) }
            }
            // o erro pode chegar antes das informações do arquivo, e o alvo da conversão depende delas
            if (!ensureAnalyzed(id)) return@launch sourceUnavailable()
            load(conversionUrl(id), pos, hls = true)
        }
        return true
    }

    /** O arquivo abriu, mas nenhuma faixa de vídeo (ou de áudio) dele toca aqui: o ExoPlayer não acusa erro nesse caso. */
    private fun convertIfUnsupported(tracks: Tracks): Boolean {
        val missing = listOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO)
            .any { tracks.containsType(it) && !tracks.isTypeSupported(it, true) }
        if (missing && retryWithoutCopy()) return true
        return missing && tryOtherSource(unsupportedVideoCodecs(tracks))
    }

    private fun unsupportedVideoCodecs(tracks: Tracks): List<String> = tracks.groups
        .filter { it.type == C.TRACK_TYPE_VIDEO && !it.isSupported(true) }
        .flatMap { group -> (0 until group.length).mapNotNull { INDEXER_CODECS[group.getTrackFormat(it).sampleMimeType] } }
        .distinct()

    /** Reprodução direta: o link do TorBox quando houver, senão o arquivo pelo Jellyfin. */
    private fun directUrl(id: String) = torboxLink ?: jf.directStreamUrl(id)

    /**
     * O link do TorBox parou de responder (vencido depois de uma pausa longa, recusado, rede caiu de vez): pede um link
     * novo ao indexador, uma vez; se não vier ou falhar de novo, volta para o caminho de antes, pelo Jellyfin.
     */
    private fun renewTorboxLink(pos: Long) {
        val id = itemId ?: return
        if (torboxRenewed) {
            leaveForLists(id, pos)
            return
        }
        torboxRenewed = true
        player?.stop()
        lifecycleScope.launch {
            val r = session.indexer.directVideo(id, fresh = true)
            if (player == null) return@launch
            if (r is IndexerApi.DirectVideo.Link) {
                torboxLink = r.url
                load(r.url, pos, hls = false)
            } else leaveForLists(id, pos)
        }
    }

    /**
     * Segunda falha do link do TorBox: vai direto às fontes das listas. Sem nenhuma que responda, tenta o mesmo vídeo
     * pelo Jellyfin (ele baixa do TorBox pelo servidor) e só depois a conversão.
     */
    private fun leaveForLists(id: String, pos: Long) {
        if (!tryOtherSource(orElse = { at -> leaveTorboxLink(id, at) })) leaveTorboxLink(id, pos)
    }

    private fun leaveTorboxLink(id: String, pos: Long) {
        torboxLink = null
        method = "DirectStream"
        load(jf.directStreamUrl(id), pos, hls = false)
    }

    /**
     * Reprodução direta de uma fonte HLS. Pelo indexador quando houver: pelo Jellyfin, os pedaços que o indexador
     * reescreve (/play/…/s.ts) viram caminhos do Jellyfin, que os recusa, e o vídeo acabava convertido sem precisar.
     */
    private fun directHlsUrl(id: String) = session.indexer.hlsUrl(id) ?: jf.directStreamUrl(id)

    /** Vídeo da conta TorBox: o .strm aponta para /play/tbx.<…> do indexador. */
    private fun isTorBoxSource(src: MediaSource?) = src?.path?.contains("/play/tbx.") == true

    /** Erro do próprio formato (leitura, decodificação ou saída de áudio): repetir o mesmo arquivo não resolve. */
    private fun isFormatError(code: Int) = code in 3000..5999

    private fun isTlsError(error: Throwable): Boolean = generateSequence(error as Throwable?) { it.cause }.take(10)
        .any { it is javax.net.ssl.SSLException || it is java.security.cert.CertificateException }

    /** A fonte do Jellyfin é uma lista HLS (ex.: .strm do indexador que aponta para um .m3u8). */
    private fun isHlsSource(src: MediaSource?) =
        src?.container?.split(',')?.any { it.trim().lowercase() in setOf("hls", "m3u8") } == true

    /* ---------------------------- eventos ---------------------------- */

    /**
     * Celular/tablet: vídeo vertical gira a tela para retrato e o horizontal volta para paisagem.
     * Na TV a tela não gira: o vídeo vertical aparece inteiro, com faixas nas laterais.
     */
    private fun fitOrientation(size: VideoSize) {
        if (size.width > 0 && size.height > 0) lastVideoSize = size
        if (isTvDevice || verticalMode || size.width == 0 || size.height == 0) return
        val vertical = size.height > size.width * size.pixelWidthHeightRatio
        val wanted = if (vertical) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        if (requestedOrientation != wanted) requestedOrientation = wanted
    }

    /**
     * Botão "Vertical" (celular): vídeo horizontal com a cena vertical no meio, entre faixas pretas gravadas na imagem.
     * Gira para retrato e amplia até a altura preencher a tela; as faixas saem pelas laterais.
     */
    private fun toggleVertical() {
        verticalMode = !verticalMode
        applyVertical()
        val key = current?.let { it.seriesId ?: it.id } ?: itemId
        if (key != null) session.saveVerticalVideo(key, verticalMode)
        Toast.makeText(this, if (verticalMode) "Modo vertical" else "Modo horizontal", Toast.LENGTH_SHORT).show()
    }

    private fun applyVertical() {
        view.resizeMode = if (verticalMode) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
        if (verticalMode) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        } else {
            val size = lastVideoSize
            if (size != null) fitOrientation(size) else requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    private val listener = object : Player.Listener {
        override fun onVideoSizeChanged(videoSize: VideoSize) = fitOrientation(videoSize)

        override fun onRenderedFirstFrame() { if (::cover.isInitialized) cover.dismiss() }

        override fun onPlaybackStateChanged(state: Int) {
            when (state) {
                Player.STATE_BUFFERING -> if (isLive) {
                    handler.removeCallbacks(stallTask)
                    handler.postDelayed(stallTask, 15_000)
                }
                Player.STATE_READY -> {
                    loadReady = true
                    if (playingTorboxLink) torboxRenewed = false
                    handler.removeCallbacks(startTimeout)
                    reportLiveStart()
                    if (!started) {
                        started = true
                        if (!isLive) {
                            report { id, ticks, _ -> jf.reportStart(id, ticks, method, playSession) }
                            handler.postDelayed(progressTask, 10_000)
                            peekLogo(view.controllerShowTimeoutMs.toLong())
                        }
                    }
                }
                Player.STATE_ENDED -> if (!isLive) {
                    endedNaturally = true
                    if (next != null && !nextDismissed) playNext() else finish()
                } else {
                    reconnect("A transmissão foi interrompida")   // fonte fechou a conexão: abre de novo
                }
                else -> Unit
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!isLive && started && !isFinishing) {
                if (view.isControllerFullyVisible) { if (playWhenReady) handler.post(hideOsd) }
                else showPauseOsd(!playWhenReady)
            }
            // Só conta como pausa do usuário o que veio do controle/botões (ou fone desconectado / ligação)
            userPaused = !playWhenReady && reason in setOf(
                Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST,
                Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS,
                Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY,
            )
            updateLogo()
        }

        override fun onTracksChanged(tracks: Tracks) {
            if (!convertIfUnsupported(tracks)) restoreTracks()
        }

        override fun onCues(cueGroup: CueGroup) {
            if (::outlineSubs.isInitialized) outlineSubs.setCues(cueGroup.cues)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) { reconnects = 0; networkRetries = 0; handler.removeCallbacks(stallTask) }
            if (started && !isLive) report { id, ticks, paused -> jf.reportProgress(id, ticks, paused, method, playSession) }
        }

        override fun onPlayerError(error: PlaybackException) {
            val p = player ?: return
            if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                p.seekToDefaultPosition()
                p.prepare()
                return
            }
            if (isLive) { reconnect(error.errorCodeName); return }
            // Reprodução direta de uma lista HLS aberta como arquivo comum: tenta de novo avisando que é HLS,
            // antes de pedir outra fonte ou a conversão (o vídeo costuma tocar direto, sem ocupar o servidor)
            if (isFormatError(error.errorCode) && !currentIsHls && !currentDirectHls && !triedDirectHls && itemId != null && !playingTorboxLink &&
                (error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED || sourceIsHls)) {
                triedDirectHls = true
                sourceIsHls = true
                val pos = p.currentPosition.coerceAtLeast(intent.getLongExtra(EXTRA_START_TICKS, 0L) / TICKS_PER_MS)
                // entrada da lista no lugar do TorBox: é ela que se reabre como HLS, não o item do Jellyfin
                load(if (torboxEntry != null) currentUrl else itemId?.let(::directHlsUrl) ?: currentUrl, pos, hls = false, m3u8 = true)
                return
            }
            // Lista do indexador recusada (item que não é dele, sessão vencida): volta para a lista pelo Jellyfin,
            // que serve fontes HLS com endereços completos
            if (currentIndexerHls && (isFormatError(error.errorCode) || error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)) {
                val id = itemId ?: return
                val pos = p.currentPosition.coerceAtLeast(intent.getLongExtra(EXTRA_START_TICKS, 0L) / TICKS_PER_MS)
                load(jf.directStreamUrl(id), pos, hls = false, m3u8 = true)
                return
            }
            // Certificado recusado pelo aparelho no link do TorBox: link novo não adianta; vai já pelo Jellyfin
            if (playingTorboxLink && isTlsError(error)) {
                directTlsFailed = true
                val id = itemId ?: return
                leaveTorboxLink(id, p.currentPosition.coerceAtLeast(intent.getLongExtra(EXTRA_START_TICKS, 0L) / TICKS_PER_MS))
                return
            }
            // Link do TorBox recusado (vencido) ou rede que não voltou com as novas tentativas: link novo, depois Jellyfin.
            // Erro de formato não entra aqui: o arquivo é o mesmo pelo Jellyfin, e segue para a conversão.
            if (playingTorboxLink && !isFormatError(error.errorCode) &&
                (error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS || networkRetries >= MAX_NETWORK_RETRIES)) {
                renewTorboxLink(p.currentPosition.coerceAtLeast(intent.getLongExtra(EXTRA_START_TICKS, 0L) / TICKS_PER_MS))
                return
            }
            // Link do TorBox que nunca chegou a tocar (ex.: Apotecária): insistir na mesma conexão (1 + 2 + 4 s) e pedir
            // outro link só atrasa. Recusado pelo servidor (link vencido) ainda ganha um link novo; o resto vai às listas.
            if (playingTorboxLink && !started && !isFormatError(error.errorCode)) {
                val id = itemId ?: return
                val pos = p.currentPosition.coerceAtLeast(intent.getLongExtra(EXTRA_START_TICKS, 0L) / TICKS_PER_MS)
                if (error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS && !torboxRenewed) renewTorboxLink(pos)
                else leaveForLists(id, pos)
                return
            }
            // HLS direto com pedaço recusado (endereços relativos que só valem no indexador): não adianta insistir
            val hlsRefused = currentDirectHls && error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
            if (!isFormatError(error.errorCode) && !hlsRefused && networkRetries < MAX_NETWORK_RETRIES) {
                // Falha de rede: insiste na mesma fonte (1 s, 2 s, 4 s) antes de pedir conversão
                val delayMs = 1000L shl networkRetries
                networkRetries++
                Toast.makeText(this@PlayerActivity, "Conexão instável. Tentando de novo…", Toast.LENGTH_SHORT).show()
                handler.postDelayed({ player?.prepare() }, delayMs)
                return
            }
            if (isFormatError(error.errorCode) && retryWithoutCopy()) return
            if (!tryOtherSource()) {
                Toast.makeText(this@PlayerActivity, "Não foi possível reproduzir: ${error.errorCodeName}", Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }

    /** Sinal ao vivo caiu: reconecta sem desistir, com espera crescente (até 15 s entre tentativas). */
    private fun reconnect(reason: String) {
        handler.removeCallbacks(stallTask)
        if (reconnectPending || player == null) return
        reconnectPending = true
        reconnects++
        val msg = if (reconnects <= 3) "Sinal perdido. Reconectando…" else "Sem sinal ($reason). Tentando de novo ($reconnects)…"
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        handler.postDelayed({
            reconnectPending = false
            if (player != null && !inBackground) { userPaused = false; load(currentUrl, 0, currentIsHls, currentIsHls || currentDirectHls) }
        }, (1500L * reconnects).coerceAtMost(15_000L))
    }

    private fun report(block: suspend (id: String, ticks: Long, paused: Boolean) -> Unit) {
        val p = player ?: return
        val id = itemId ?: return
        val ticks = if (isLive) 0L else p.currentPosition * TICKS_PER_MS
        val paused = !p.isPlaying
        App.scope.launch { runCatching { block(id, ticks, paused) } }
    }

    /* ---------------------------- botões e menus ---------------------------- */

    /**
     * Coloca os ícones de Legendas, Áudio e Qualidade na barra inferior do player, ao lado dos
     * controles padrão. Se o layout do Media3 mudar, cai para uma barra própria no canto inferior.
     */
    private fun installControls() {
        val buttons = buildList {
            add(iconButton(R.drawable.ic_sb_subtitles, "Legendas") { showSubtitles() })
            add(iconButton(R.drawable.ic_sb_audio, "Áudio") { showAudio() })
            if (!isLive) add(iconButton(R.drawable.ic_sb_hd, "Qualidade") { showQuality() })
            if (!isLive && session.indexer.enabled) add(iconButton(R.drawable.ic_sb_sources, "Fontes") { showSources() })
            if (!isTvDevice) add(iconButton(R.drawable.ic_sb_vertical, "Vertical") { toggleVertical() })
        }
        val basicId = resources.getIdentifier("exo_basic_controls", "id", packageName)
        val basic: ViewGroup? = if (basicId != 0) view.findViewById(basicId) else null
        if (basic != null) {
            buttons.reversed().forEach { basic.addView(it, 0) }
        } else {
            buttons.forEach { optionsBar.addView(it) }
        }
        // Celular/tablet: "voltar" no canto superior esquerdo (e, na TV ao vivo, a lista de canais).
        // Na TV o controle remoto já tem o botão voltar.
        val tvBox = isTvDevice
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            addView(roundButton(R.drawable.ic_sb_back, "Voltar") { finish() })
            if (isLive) addView(roundButton(R.drawable.ic_sb_list, "Canais") { openSide() },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(10) })
        }
        if (!tvBox) {
            (view.parent as? FrameLayout)?.addView(top, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START,
            ).apply { setMargins(dp(14), dp(14), 0, 0) })
        }
        // Telas de toque são estreitas: o aviso de avançar/pausar desce para não encostar no logo
        if (!tvBox) (seekOsd.layoutParams as FrameLayout.LayoutParams).topMargin = dp(76)
        // Logo de filmes e séries: nas telas de toque fica ao lado do botão voltar
        logoView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_START
            alpha = 0f
            visibility = View.GONE
        }
        (view.parent as? FrameLayout)?.addView(logoView, FrameLayout.LayoutParams(
            dp(if (tvBox) 240 else 140), dp(if (tvBox) 96 else 56), Gravity.TOP or Gravity.START,
        ).apply { setMargins(dp(if (tvBox) 32 else 72), dp(if (tvBox) 10 else 14), 0, 0) })
        view.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v ->
            controlsVisible = v == View.VISIBLE
            updateLogo()
            if (basic == null) optionsBar.visibility = v
            top.visibility = if (tvBox) View.GONE else v
            // Barra aberta: esconde o aviso "Pausado"; fechou pausado: mostra de novo
            if (!isLive && ::seekOsd.isInitialized) {
                if (v == View.VISIBLE) { handler.removeCallbacks(hideOsd); seekOsd.hide() }
                else if (player?.playWhenReady == false) showPauseOsd(true)
            }
        })
    }

    /** Capa de carregamento (fundo + logo pulsando) até o primeiro quadro; sem logo fica a bolinha de sempre. */
    private fun showCover(backdropUrl: String?, logoUrl: String?) {
        if (!::cover.isInitialized || isLive || logoUrl.isNullOrBlank()) return
        view.setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
        cover.show(backdropUrl, logoUrl)
        if (!cover.covering) view.setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
    }

    /** Troca a imagem do logo (null = sem logo: nada aparece). */
    private fun setLogo(url: String?) {
        if (!::logoView.isInitialized || url == logoUrl) return
        logoUrl = url
        logoRequest?.dispose()
        logoView.setImageDrawable(null)
        updateLogo()
        if (url == null) return
        logoRequest = imageLoader.enqueue(
            ImageRequest.Builder(this).data(url)
                .size(logoView.layoutParams.width, logoView.layoutParams.height)
                .target(onSuccess = { logoView.setImageDrawable(it); updateLogo() })
                .build()
        )
    }

    /** Mostra o logo junto com os controles ou enquanto estiver pausado. */
    private fun updateLogo() {
        if (!::logoView.isInitialized) return
        val show = logoView.drawable != null && !episodesOpen &&
            (controlsVisible || logoPeek || player?.playWhenReady == false)
        logoView.animate().cancel()
        if (show) {
            logoView.visibility = View.VISIBLE
            logoView.animate().alpha(1f).setDuration(200).start()
        } else {
            logoView.animate().alpha(0f).setDuration(200).withEndAction { logoView.visibility = View.GONE }.start()
        }
    }

    /** Mostra o logo por um tempo sem abrir a barra (assim OK e ←/→ continuam pausando e avançando). */
    private fun peekLogo(ms: Long) {
        logoPeek = true
        updateLogo()
        handler.removeCallbacks(endLogoPeek)
        handler.postDelayed(endLogoPeek, ms)
    }

    /** Botão redondo semitransparente (voltar / canais) para telas de toque. */
    private fun roundButton(icon: Int, label: String, onClick: () -> Unit): ImageButton = ImageButton(this).apply {
        setImageResource(icon)
        contentDescription = label
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(12), dp(12), dp(12), dp(12))
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x99000000.toInt()) }
        minimumWidth = dp(48); minimumHeight = dp(48)
        setOnClickListener { onClick() }
    }

    private fun iconButton(icon: Int, label: String, onClick: () -> Unit): ImageButton = ImageButton(this).apply {
        setImageResource(icon)
        contentDescription = label
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(10), dp(10), dp(10), dp(10))
        isFocusable = true
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), circle(0xFFFF7A00.toInt()))
            addState(intArrayOf(android.R.attr.state_pressed), circle(0x66FF7A00))
            addState(intArrayOf(), circle(Color.TRANSPARENT))
        }
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
    }

    private fun circle(color: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }

    /** Aplica tamanho, cor e fundo escolhidos para a legenda. */
    private fun applySubtitleStyle() {
        val sv = view.subtitleView ?: return
        val size = SubtitleStyle.SIZES.getOrElse(session.subSize) { SubtitleStyle.SIZES[1] }.second
        val color = SubtitleStyle.COLORS.getOrElse(session.subColor) { SubtitleStyle.COLORS[0] }.second
        val (bg, edge) = when (session.subBackground) {
            1 -> Color.TRANSPARENT to CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW
            2 -> 0x99000000.toInt() to CaptionStyleCompat.EDGE_TYPE_NONE
            3 -> Color.BLACK to CaptionStyleCompat.EDGE_TYPE_NONE
            else -> Color.TRANSPARENT to CaptionStyleCompat.EDGE_TYPE_OUTLINE
        }
        sv.setApplyEmbeddedStyles(false)
        sv.setApplyEmbeddedFontSizes(false)
        val fraction = SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * 1.15f * size
        sv.setFractionalTextSize(fraction)
        sv.setBottomPaddingFraction(0.08f)
        val outline = session.subBackground !in 1..3
        if (outline) {
            // Contorno: o texto é desenhado pela nossa camada (contorno grosso). O SubtitleView
            // fica com texto invisível e só mostra legendas em imagem (PGS/VobSub).
            sv.setStyle(CaptionStyleCompat(Color.TRANSPARENT, Color.TRANSPARENT, Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_NONE, Color.TRANSPARENT, Typeface.DEFAULT_BOLD))
            if (!::outlineSubs.isInitialized) {
                outlineSubs = OutlineSubtitles(this)
                (sv.parent as? ViewGroup)?.let { parent ->
                    parent.addView(outlineSubs, parent.indexOfChild(sv) + 1, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                }
                player?.let { outlineSubs.setCues(it.currentCues.cues) }
            }
            outlineSubs.textColor = color
            outlineSubs.sizeFraction = fraction
            outlineSubs.bottomPaddingFraction = 0.08f
            outlineSubs.visibility = View.VISIBLE
        } else {
            sv.setStyle(CaptionStyleCompat(color, bg, Color.TRANSPARENT, edge, Color.BLACK, Typeface.DEFAULT_BOLD))
            if (::outlineSubs.isInitialized) outlineSubs.visibility = View.GONE
        }
    }

    private fun showAppearance() {
        val items = listOf(
            "Tamanho: " + SubtitleStyle.SIZES.getOrElse(session.subSize) { SubtitleStyle.SIZES[1] }.first,
            "Cor: " + SubtitleStyle.COLORS.getOrElse(session.subColor) { SubtitleStyle.COLORS[0] }.first,
            "Fundo: " + SubtitleStyle.BACKGROUNDS.getOrElse(session.subBackground) { SubtitleStyle.BACKGROUNDS[0] },
        )
        choose("Aparência da legenda", items, -1) { i ->
            when (i) {
                0 -> choose("Tamanho", SubtitleStyle.SIZES.map { it.first }, session.subSize) { v -> session.subSize = v; applySubtitleStyle(); showAppearance() }
                1 -> choose("Cor", SubtitleStyle.COLORS.map { it.first }, session.subColor) { v -> session.subColor = v; applySubtitleStyle(); showAppearance() }
                else -> choose("Fundo", SubtitleStyle.BACKGROUNDS, session.subBackground) { v -> session.subBackground = v; applySubtitleStyle(); showAppearance() }
            }
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun choose(title: String, labels: List<String>, checked: Int, onPick: (Int) -> Unit) {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { d, which -> d.dismiss(); onPick(which) }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun showMenu() {
        val options = mutableListOf("Legendas", "Áudio")
        if (!isLive) options += "Qualidade"
        if (!isLive && session.indexer.enabled) options += "Fontes"
        choose("Opções", options, -1) { i ->
            when (options[i]) {
                "Legendas" -> showSubtitles()
                "Áudio" -> showAudio()
                "Qualidade" -> showQuality()
                "Fontes" -> showSources()
            }
        }
    }

    private fun showQuality() {
        // Em "Original" caindo na conversão, nada fica marcado e dá para pedir o arquivo original de novo
        val converting = quality == 0 && currentIsHls
        choose("Qualidade", QUALITIES.map { it.first }, if (converting) -1 else quality) { i ->
            if (i == quality && !converting) return@choose
            quality = i
            session.maxBitrate = QUALITIES[i].second
            if (i == 0) triedHls = false
            reload()
        }
    }

    /** Opção da lista de legendas. */
    private sealed interface SubOption {
        val label: String
        data object Off : SubOption { override val label = "Desligadas" }
        data class Embedded(val group: Tracks.Group, val index: Int, override val label: String) : SubOption
        data class FromServer(val stream: MediaStream, override val label: String) : SubOption
        data object Download : SubOption { override val label = "Baixar legenda da internet…" }
        data object Sync : SubOption { override val label = "Sincronia da legenda (adiantar/atrasar)" }
        data object Appearance : SubOption { override val label = "Aparência da legenda…" }
    }

    private fun showSubtitles() {
        val p = player ?: return
        val options = mutableListOf<SubOption>(SubOption.Off)
        var checked = 0
        val textDisabled = p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)

        // Faixas que o player já conhece (embutidas no arquivo ou a VTT carregada)
        for (group in p.currentTracks.groups) {
            if (group.type != C.TRACK_TYPE_TEXT) continue
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val f = group.getTrackFormat(i)
                val label = listOfNotNull(f.label, f.language?.uppercase()).joinToString(" · ").ifBlank { "Legenda ${options.size}" }
                options += SubOption.Embedded(group, i, label)
                if (!textDisabled && group.isTrackSelected(i)) checked = options.lastIndex
            }
        }
        // Legendas de texto do servidor ainda não carregadas (externas, ou todas quando há conversão)
        val src = source
        if (src != null && itemId != null) {
            val loaded = externalSub?.index
            serverSubs(src)
                .filter { it.index != loaded }
                .forEach { options += SubOption.FromServer(it, "${it.label} (servidor)") }
        }
        if (itemId != null && !isLive) options += SubOption.Download
        if (!textDisabled) options += SubOption.Sync
        options += SubOption.Appearance
        if (options.size <= 2 && src == null && itemId != null && !isLive) {
            Toast.makeText(this, "Carregando lista de legendas…", Toast.LENGTH_SHORT).show()
        }

        choose("Legendas", options.map { it.label }, checked) { i ->
            when (val o = options[i]) {
                SubOption.Off -> {
                    rememberSub(TrackChoice(off = true))
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                }
                is SubOption.Embedded -> {
                    val f = o.group.getTrackFormat(o.index)
                    rememberSub(TrackChoice(language = f.language, label = f.label, forced = isForced(f.selectionFlags)))
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .setOverrideForType(TrackSelectionOverride(o.group.mediaTrackGroup, o.index))
                        .build()
                }
                is SubOption.FromServer -> {
                    externalSub = o.stream
                    rememberSub(o.stream.toChoice())
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
                    reloadKeepingSource()
                }
                SubOption.Download -> searchOnline()
                SubOption.Sync -> showSync()
                SubOption.Appearance -> showAppearance()
            }
        }
    }

    /* ------------- sincronia da legenda: barra estilo volume (← adianta, → atrasa) ------------- */

    private lateinit var syncBar: SubtitleSyncBar
    private val syncOpen get() = ::syncBar.isInitialized && syncBar.visibility == View.VISIBLE
    private val hideSync = Runnable { closeSync() }
    // Atrasar faz a legenda "voltar no tempo": recarrega a posição (uma vez, quando parar de apertar)
    private val resyncSubs = Runnable { player?.let { it.seekTo(it.currentPosition) } }

    private fun buildSyncBar(root: FrameLayout) {
        syncBar = SubtitleSyncBar(this).apply {
            visibility = View.GONE
            hintText = if (isTvDevice) "←  adianta   ·   atrasa  →   ·   OK ou Voltar fecha" else "Toque à esquerda para adiantar e à direita para atrasar"
            onTap = { advance -> stepSync(advance) }
        }
        // No alto da tela: a legenda continua visível embaixo enquanto ajusta
        root.addView(syncBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { topMargin = dp(36); marginStart = dp(16); marginEnd = dp(16) })
    }

    private fun showSync() {
        view.hideController()
        syncBar.offsetMs = SubtitleSync.offsetMs
        syncBar.visibility = View.VISIBLE
        syncBar.bringToFront()
        handler.removeCallbacks(hideSync)
        handler.postDelayed(hideSync, SYNC_IDLE_MS)
    }

    private fun closeSync() {
        handler.removeCallbacks(hideSync)
        if (::syncBar.isInitialized) syncBar.visibility = View.GONE
    }

    private fun stepSync(advance: Boolean) {
        val before = SubtitleSync.offsetMs
        SubtitleSync.set(before + if (advance) SubtitleSync.STEP_MS else -SubtitleSync.STEP_MS)
        syncBar.offsetMs = SubtitleSync.offsetMs
        if (SubtitleSync.offsetMs < before) {
            handler.removeCallbacks(resyncSubs)
            handler.postDelayed(resyncSubs, 700)
        }
        handler.removeCallbacks(hideSync)
        handler.postDelayed(hideSync, SYNC_IDLE_MS)
    }

    /** Com a barra aberta: ← adianta, → atrasa (segurar repete), OK/Voltar fecham, o resto é ignorado. */
    private fun syncKey(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> if (down) stepSync(advance = true)
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (down) stepSync(advance = false)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BUTTON_A,
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN ->
                if (down && event.repeatCount == 0) closeSync()
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> return false
            else -> return false
        }
        return true
    }

    /** Legendas do servidor que o player só mostra se forem carregadas como arquivo à parte. */
    private fun serverSubs(src: MediaSource) = src.subtitles.filter { (it.isExternal || currentIsHls) && (it.isText || it.isExternal) }

    private fun isForced(selectionFlags: Int) = (selectionFlags and C.SELECTION_FLAG_FORCED) != 0

    private fun MediaStream.toChoice() = TrackChoice(language = language, label = label, forced = isForced)

    private fun rememberSub(choice: TrackChoice) {
        subPicked = true
        subRestored = true
        savedSub = choice
        session.saveTrackChoice("sub", current?.seriesId, choice)
    }

    private fun rememberAudio(choice: TrackChoice) {
        audioPicked = true
        audioRestored = true
        savedAudio = choice
        session.saveTrackChoice("audio", current?.seriesId, choice)
    }

    private fun restoreTracks() {
        if (!restoreAudio()) restoreSubtitle()
    }

    /** Aplica o áudio lembrado. Devolve true se precisou recarregar a fonte (a legenda fica para depois). */
    private fun restoreAudio(): Boolean {
        val p = player ?: return false
        val choice = savedAudio ?: return false
        if (audioRestored || isLive || p.currentTracks.isEmpty) return false
        if (currentIsHls) {
            // Na conversão o servidor manda uma faixa só: a troca é pedida na URL
            val streams = source?.streams?.filter { it.type == "Audio" } ?: return false
            audioRestored = true
            val best = streams.maxByOrNull { trackScore(choice, it.language, it.label, choice.forced) } ?: return false
            if (trackScore(choice, best.language, best.label, choice.forced) == 0) return false
            val playing = audioIndex ?: streams.first().index     // sem índice na URL o Jellyfin usa a primeira
            if (best.index == playing) return false
            audioIndex = best.index
            reload()
            return true
        }
        audioRestored = true
        var bestScore = 0
        var override: TrackSelectionOverride? = null
        for (group in p.currentTracks.groups) {
            if (group.type != C.TRACK_TYPE_AUDIO) continue
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val f = group.getTrackFormat(i)
                val score = trackScore(choice, f.language, f.label, choice.forced)
                if (score > bestScore) { bestScore = score; override = TrackSelectionOverride(group.mediaTrackGroup, i) }
            }
        }
        override?.let { p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setOverrideForType(it).build() }
        return false
    }

    /** Idioma sem a região ("pt-BR", "por" e "pob" viram "pt"). */
    private fun newPlaySession() = UUID.randomUUID().toString().replace("-", "")

    /**
     * Faixa de áudio pedida na conversão: a lembrada ou a do idioma preferido; sem nenhuma parecida, a marcada como
     * padrão no arquivo. Sem o índice na URL o Jellyfin usa a primeira faixa, que num arquivo com várias dublagens
     * costuma ser qualquer uma (ex.: espanhol de "Diários de uma Apotecária").
     */
    private fun preferredAudioIndex(): Int? {
        val streams = source?.streams?.filter { it.type == "Audio" }.orEmpty()
        if (streams.isEmpty()) return null
        val choice = savedAudio ?: TrackChoice(language = session.audioLang)
        val best = streams.maxByOrNull { trackScore(choice, it.language, it.label, choice.forced) }
        if (best != null && trackScore(choice, best.language, best.label, choice.forced) > 0) return best.index
        return (streams.firstOrNull { it.isDefault } ?: streams.first()).index
    }

    private fun baseLanguage(lang: String?): String? =
        lang?.ifBlank { null }?.let { Util.normalizeLanguageCode(it) }?.lowercase()?.substringBefore('-')?.let { if (it == "pob") "pt" else it }

    /** Quanto uma faixa se parece com a legenda lembrada (0 = não serve). Forçada só combina com forçada. */
    private fun trackScore(choice: TrackChoice, language: String?, label: String?, forced: Boolean): Int {
        if (forced != choice.forced) return 0
        val sameLabel = label != null && label.equals(choice.label, ignoreCase = true)
        val wanted = baseLanguage(choice.language) ?: return if (sameLabel) 1 else 0
        if (baseLanguage(language) != wanted) return 0
        val sameRegion = language.equals(choice.language, ignoreCase = true)
        return 1 + (if (sameRegion) 1 else 0) + (if (sameLabel) 2 else 0)
    }

    /** Aplica a legenda lembrada assim que as faixas do player e as do servidor estiverem disponíveis. */
    private fun restoreSubtitle() {
        val p = player ?: return
        val choice = savedSub ?: return
        if (subRestored || isLive || p.currentTracks.isEmpty) return
        if (choice.off) {
            subRestored = true
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            return
        }
        val src = source ?: return
        subRestored = true
        var bestScore = 0
        var apply: (() -> Unit)? = null
        for (group in p.currentTracks.groups) {
            if (group.type != C.TRACK_TYPE_TEXT) continue
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val f = group.getTrackFormat(i)
                val score = trackScore(choice, f.language, f.label, isForced(f.selectionFlags))
                if (score > bestScore) {
                    bestScore = score
                    apply = {
                        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                            .build()
                    }
                }
            }
        }
        // Com uma legenda do servidor já carregada ela aparece nas faixas acima: não recarrega de novo
        if (externalSub == null) for (s in serverSubs(src)) {
            val score = trackScore(choice, s.language, s.label, s.isForced)
            if (score > bestScore) {
                bestScore = score
                apply = {
                    externalSub = s
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
                    reloadKeepingSource()
                }
            }
        }
        apply?.invoke()
    }

    /** Recarrega a fonte atual (mesma URL) para anexar a legenda escolhida. */
    private fun reloadKeepingSource() {
        val pos = player?.currentPosition ?: 0
        load(currentUrl, pos, currentIsHls, currentIsHls || currentDirectHls)
    }

    private fun searchOnline() {
        val id = itemId ?: return
        Toast.makeText(this, "Procurando legendas…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val lang = session.subtitleLang
            val found = runCatching { jf.searchSubtitles(id, lang) }
            found.onFailure {
                Toast.makeText(this@PlayerActivity, "Busca indisponível: ${it.friendly()}. Confira o plugin de legendas no Jellyfin.", Toast.LENGTH_LONG).show()
            }
            val list = found.getOrNull() ?: return@launch
            if (list.isEmpty()) {
                Toast.makeText(this@PlayerActivity, "Nenhuma legenda encontrada.", Toast.LENGTH_LONG).show()
                return@launch
            }
            val top = list.sortedByDescending { it.downloads ?: 0 }.take(25)
            choose("Legendas encontradas", top.map { "${it.name} · ${it.provider}" }, -1) { i -> download(id, top[i].id) }
        }
    }

    private fun download(id: String, subtitleId: String) {
        Toast.makeText(this, "Baixando legenda…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val before = source?.subtitles?.map { it.index }?.toSet().orEmpty()
            try {
                jf.downloadSubtitle(id, subtitleId)
                // O servidor leva alguns segundos para registrar a nova legenda
                var added: MediaStream? = null
                repeat(6) {
                    if (added != null) return@repeat
                    delay(2000)
                    val src = runCatching { jf.playbackInfo(id).sources.firstOrNull() }.getOrNull() ?: return@repeat
                    source = src
                    added = src.subtitles.filter { it.index !in before }.maxByOrNull { it.index }
                }
                val sub = added
                if (sub == null) {
                    Toast.makeText(this@PlayerActivity, "Legenda baixada. Abra o menu Legendas em instantes.", Toast.LENGTH_LONG).show()
                } else {
                    externalSub = sub
                    rememberSub(sub.toChoice())
                    player?.let { p ->
                        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).build()
                    }
                    reloadKeepingSource()
                    Toast.makeText(this@PlayerActivity, "Legenda aplicada.", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Toast.makeText(this@PlayerActivity, "Não foi possível baixar: ${e.friendly()}", Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * Botão Fontes: as outras fontes do mesmo episódio (ou filme). No vídeo do TorBox aparecem o TorBox e as listas,
     * e a escolha vale só para esta reprodução; no item da lista, a escolha fica para o item, como no painel.
     * A troca automática quando a fonte falha continua igual; isto é só para escolher à mão (ex.: outro idioma).
     */
    private fun showSources() {
        val id = itemId ?: return
        lifecycleScope.launch {
            val list = try {
                session.indexer.sources(id, torboxEntry)
            } catch (e: Exception) {
                Toast.makeText(this@PlayerActivity, "Não foi possível ver as fontes: ${e.friendly()}", Toast.LENGTH_LONG).show()
                return@launch
            }
            val kind = list.kind
            if (kind == null || list.options.size < 2 && !(kind == "managed" && list.pinned)) {
                Toast.makeText(this@PlayerActivity, "Este vídeo não tem outras fontes.", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val entries = mutableListOf<Pair<String, String>>()       // texto, id
            if (kind == "managed" && list.pinned) entries += "Automática (o servidor escolhe)" to "auto"
            list.options.forEach { o -> entries += sourceLabel(o) to o.id }
            val checked = entries.indexOfFirst { (_, oid) -> list.options.any { it.id == oid && it.current } }
            choose("Fontes", entries.map { it.first }, checked) { i ->
                val pick = entries[i].second
                if (i == checked) return@choose
                applySource(id, pick)
            }
        }
    }

    private fun sourceLabel(o: SourceOption): String {
        val name = o.source.substringBeforeLast('.').ifBlank { "Lista" }
        return listOf(name, o.language, o.quality).filter { it.isNotBlank() }.joinToString(" · ")
    }

    /** O servidor testa a escolhida antes; se ela não responde, nada muda e a reprodução atual continua. */
    private fun applySource(id: String, pick: String) {
        Toast.makeText(this, "Testando a fonte…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val r = try {
                session.indexer.useSource(id, pick)
            } catch (e: Exception) {
                Toast.makeText(this@PlayerActivity, "Fonte não trocada: ${e.friendly()}", Toast.LENGTH_LONG).show()
                return@launch
            }
            val p = player ?: return@launch
            val pos = p.currentPosition.coerceAtLeast(0)
            if (currentIsHls) {           // estava na conversão: encerra a do servidor antes de abrir a nova fonte
                val old = playSession
                playSession = newPlaySession()
                App.scope.launch { runCatching { jf.stopEncoding(old) } }
            }
            // fonte nova: as tentativas e a conversão recomeçam do zero
            triedHls = false; triedDirectHls = false; copyFailed = false; sourceSwaps = 0; sourceSwapped = false
            torboxRenewed = false; audioIndex = null; audioRestored = false; subRestored = false; triedEntries.clear()
            p.stop()
            when (r.reload) {
                "entry" -> {
                    playEntry(id, r.entry ?: return@launch, r.hls, pos)
                }
                "torbox" -> {
                    torboxEntry = null
                    val d = session.indexer.directVideo(id)
                    torboxLink = (d as? IndexerApi.DirectVideo.Link)?.url
                    method = if (torboxLink != null) "DirectPlay" else "DirectStream"
                    load(directUrl(id), pos, hls = false)
                }
                else -> {                 // item da lista: o mesmo STRM já aponta para a fonte escolhida
                    torboxEntry = null
                    source = null
                    sourceIsHls = false
                    if (QUALITIES[quality].second != 0) {
                        method = "Transcode"
                        if (!ensureAnalyzed(id)) return@launch sourceUnavailable()
                        load(conversionUrl(id), pos, hls = true)
                    } else {
                        method = "DirectStream"
                        load(jf.directStreamUrl(id), pos, hls = false)
                        source = analyze(id).await()
                        if (isHlsSource(source)) {
                            sourceIsHls = true
                            triedDirectHls = true
                            load(directHlsUrl(id), pos, hls = false, m3u8 = true)
                        }
                    }
                    restoreTracks()
                }
            }
            Toast.makeText(this@PlayerActivity, "Fonte trocada.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showAudio() {
        val p = player ?: return
        val groups = p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        val entries = mutableListOf<Pair<String, () -> Unit>>()
        var checked = -1
        for (g in groups) for (i in 0 until g.length) {
            if (!g.isTrackSupported(i)) continue
            val f = g.getTrackFormat(i)
            val ch = when (f.channelCount) { 1 -> "Mono"; 2 -> "Estéreo"; 6 -> "5.1"; 8 -> "7.1"; else -> null }
            val label = listOfNotNull(f.label, f.language?.uppercase(), ch).joinToString(" · ").ifBlank { "Faixa ${entries.size + 1}" }
            if (g.isTrackSelected(i)) checked = entries.size
            val action: () -> Unit = {
                rememberAudio(TrackChoice(language = f.language, label = f.label))
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i)).build()
            }
            entries += label to action
        }
        // Na conversão HLS só vem 1 faixa: oferece as do servidor
        val src = source
        if (currentIsHls && src != null && !isLive) {
            src.streams.filter { it.type == "Audio" }.forEach { a ->
                val action: () -> Unit = { rememberAudio(a.toChoice()); audioIndex = a.index; reload() }
                entries += "${a.label} (servidor)" to action
            }
        }
        if (entries.isEmpty()) {
            Toast.makeText(this, "Só há uma faixa de áudio.", Toast.LENGTH_SHORT).show()
            return
        }
        choose("Áudio", entries.map { it.first }, checked) { i -> entries[i].second() }
    }

    /* ------------------- pular abertura / próximo episódio ------------------- */

    private fun pill(text: String, primary: Boolean) = TextView(this).apply {
        this.text = text
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setPadding(dp(18), dp(11), dp(18), dp(11))
        isClickable = true
        tag = primary
        background = pillBg(false, primary)
    }

    private fun pillBg(selected: Boolean, primary: Boolean) = GradientDrawable().apply {
        cornerRadius = dp(10).toFloat()
        when {
            selected -> setColor(0xFFFF7A00.toInt())
            primary -> { setColor(0xE6202020.toInt()); setStroke(dp(2), 0xFFFF7A00.toInt()) }
            else -> { setColor(0xCC202020.toInt()); setStroke(dp(1), 0x55FFFFFF) }
        }
    }

    private fun buildOverlays(root: FrameLayout) {
        skipButton = pill("Pular abertura", true).apply {
            visibility = View.GONE
            setOnClickListener { activeSkip?.let { seg -> player?.seekTo(seg.endTicks / TICKS_PER_MS) }; activeSkip = null; visibility = View.GONE }
        }
        root.addView(skipButton, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END)
            .apply { bottomMargin = dp(110); marginEnd = dp(32) })

        nextTitle = TextView(this).apply { setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); typeface = Typeface.DEFAULT_BOLD; maxLines = 2 }
        nextCountdown = TextView(this).apply { setTextColor(0xFFBDBDBD.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f) }
        nextPlay = pill("▶  Assistir agora", true).apply { setOnClickListener { playNext() } }
        nextCancel = pill("Cancelar", false).apply { setOnClickListener { nextDismissed = true; hideNext() } }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
            addView(nextPlay)
            addView(nextCancel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(10) })
        }
        nextCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(0xF0121212.toInt()); setStroke(dp(1), 0x33FFFFFF) }
            addView(TextView(this@PlayerActivity).apply {
                text = "PRÓXIMO EPISÓDIO"; setTextColor(0xFFFF7A00.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.12f
            })
            addView(nextTitle)
            addView(nextCountdown)
            addView(row)
        }
        root.addView(nextCard, FrameLayout.LayoutParams(dp(360), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END)
            .apply { bottomMargin = dp(110); marginEnd = dp(32) })

        // Aviso de avanço/recuo pelas setas (sem abrir os controles)
        seekOsd = PlayerOsd(this)
        root.addView(seekOsd, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { topMargin = dp(40) })

        // Lista de episódios (abre com ↓ abaixo dos controles)
        episodesTitle = TextView(this).apply {
            setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f); typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(40), 0, dp(40), dp(10))
        }
        episodesRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(36), dp(6), dp(36), dp(6)) }
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            addView(episodesRow)
        }
        episodesPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(48), 0, dp(28))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x00000000, 0xE6000000.toInt(), 0xF5000000.toInt()))
            addView(episodesTitle)
            addView(scroll)
        }
        root.addView(episodesPanel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        buildLiveViews(root)
        buildSyncBar(root)
    }

    /* ======================= TV ao vivo: faixa de informação e lista lateral ======================= */

    private fun buildLiveViews(root: FrameLayout) {
        fun tv(sizeSp: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
            setTextColor(color); setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }
        // Faixa de informação (ao trocar de canal / OK), embaixo como num decodificador
        infoNum = tv(34f, 0xFFFF7A00.toInt(), true).apply { minWidth = dp(70); gravity = Gravity.CENTER }
        infoLogo = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply { cornerRadius = dp(8).toFloat(); setColor(0xFF1E1E1E.toInt()) }
        }
        infoName = tv(22f, bold = true)
        infoNow = tv(16f, 0xFFDDDDDD.toInt())
        infoProg = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressDrawable.setTint(0xFFFF7A00.toInt())
        }
        infoNext = tv(14f, 0xFF9A9A9A.toInt())
        infoClock = tv(18f, bold = true)
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(infoName, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(infoClock)
            })
            addView(infoNow)
            addView(infoProg, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6)).apply { topMargin = dp(6); bottomMargin = dp(6) })
            addView(infoNext)
        }
        infoBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(18), dp(14), dp(22), dp(14))
            background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(0xE6101010.toInt()) }
            addView(infoNum)
            addView(infoLogo, LinearLayout.LayoutParams(dp(112), dp(63)).apply { marginStart = dp(8); marginEnd = dp(16) })
            addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(infoBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
            .apply { setMargins(dp(40), 0, dp(40), dp(28)) })

        // Aviso discreto do primeiro Voltar
        exitHint = tv(14f, 0xFFE0E0E0.toInt()).apply {
            text = "Aperte Voltar de novo para sair da TV ao vivo"
            visibility = View.GONE
            setPadding(dp(16), dp(7), dp(16), dp(7))
            background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(0x99000000.toInt()) }
        }
        root.addView(exitHint, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { topMargin = dp(24) })

        // Mensagem enviada pelo painel do Jellyfin durante a reprodução
        noticeOsd = tv(14f).apply {
            maxLines = 5
            maxWidth = dp(380)
            visibility = View.GONE
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(0xCC000000.toInt()) }
        }
        root.addView(noticeOsd, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END)
            .apply { setMargins(0, dp(24), dp(24), 0) })

        // Lista lateral (OK): canais com número, logo, "agora" e "a seguir"; ←/→ troca o grupo
        sideGroup = tv(18f, bold = true).apply {
            setPadding(dp(24), dp(28), dp(24), dp(12))
            // toque: troca o gênero (no controle remoto é ←/→)
            setOnClickListener { if (groups.size > 1) { groupIdx = (groupIdx + 1) % groups.size; renderSide() } }
        }
        sideList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, dp(12), dp(24)) }
        sideScroll = android.widget.ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(sideList) }
        sidePanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(0xF5000000.toInt(), 0xE6000000.toInt(), 0x00000000))
            addView(sideGroup)
            addView(sideScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        root.addView(sidePanel, FrameLayout.LayoutParams(dp(520), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START))
    }

    private fun headersOf(ua: String?, referer: String?): Map<String, String> = buildMap {
        referer?.ifBlank { null }?.let { ref ->
            put("Referer", ref)
            runCatching { Uri.parse(ref).let { "${it.scheme}://${it.authority}" } }.getOrNull()?.let { put("Origin", it) }
        }
    }

    /** Cabeçalhos do canal (User-Agent / Referer) para as próximas requisições. */
    private fun applyHeaders(ua: String?, referer: String?) {
        http.setUserAgent(ua?.ifBlank { null } ?: "StreamBox/Android ExoPlayer")
        http.setDefaultRequestProperties(headersOf(ua, referer))
    }

    private fun fmtClock(ms: Long) = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(ms))

    /** Mostra a faixa de informação de um canal (o atual ou o que está sendo escolhido). */
    private fun showInfo(index: Int = chIndex, sticky: Boolean = false) {
        val ch = LiveQueue.entries.getOrNull(index) ?: run {
            // sem fila (canal aberto de outro lugar): mostra só o nome
            if (title.isBlank()) return
            LiveQueue.Entry(title, null, null)
        }
        infoNum.text = if (index >= 0) LiveQueue.numberOf(index) else ""
        infoName.text = ch.name
        infoLogo.setImageDrawable(null)
        ch.logo?.let { url -> imageLoader.enqueue(ImageRequest.Builder(this).data(url).target(infoLogo).build()) }
        infoLogo.visibility = if (ch.logo != null) View.VISIBLE else View.GONE
        val now = System.currentTimeMillis()
        val hasTimes = ch.nowEnd > ch.nowStart && ch.nowStart > 0
        infoNow.text = when {
            ch.now != null && hasTimes -> "${fmtClock(ch.nowStart)} – ${fmtClock(ch.nowEnd)}   ${ch.now}"
            ch.now != null -> ch.now
            else -> "Sem guia de programação"
        }
        infoProg.visibility = if (hasTimes) View.VISIBLE else View.GONE
        if (hasTimes) infoProg.progress = (((now - ch.nowStart).toFloat() / (ch.nowEnd - ch.nowStart)).coerceIn(0f, 1f) * 1000).toInt()
        infoNext.text = ch.next?.let { "A seguir: $it" } ?: ""
        infoNext.visibility = if (ch.next != null) View.VISIBLE else View.GONE
        infoClock.text = fmtClock(now)
        infoBar.visibility = View.VISIBLE
        handler.removeCallbacks(hideInfo)
        if (!sticky) handler.postDelayed(hideInfo, 4500)
    }

    /** Sintoniza outro canal no mesmo player (rápido, sem fechar a tela). */
    private fun tuneTo(index: Int) {
        pendingIndex = -1
        val ch = LiveQueue.entries.getOrNull(index) ?: return
        if (index == chIndex) { showInfo(); return }
        val p = player ?: return
        if (chIndex >= 0) lastChIndex = chIndex
        chIndex = index
        // encerra a transmissão anterior no Jellyfin e zera o estado de reconexão
        liveTune++
        reportLiveStop()
        liveStreamId?.let(::closeLive)
        liveStreamId = null
        handler.removeCallbacks(stallTask)
        reconnects = 0; reconnectPending = false; userPaused = false; frozenMs = 0
        title = ch.name
        p.stop()
        applyHeaders(ch.userAgent, ch.referer)
        when {
            ch.jfId != null -> { itemId = ch.jfId; externalUrl = null; jfLive = true; startJellyfinLive() }
            ch.url != null -> { itemId = null; externalUrl = ch.url; jfLive = false; load(ch.url, 0, hls = ch.url.contains(".m3u8")) }
        }
        LiveQueue.saveLast(this, ch)
        showInfo()
    }

    /** Zapping (↑/↓): mostra o canal escolhido na hora e só sintoniza quando o usuário para de apertar. */
    private fun zap(delta: Int) {
        val n = LiveQueue.entries.size
        if (n < 2) return
        val base = if (pendingIndex >= 0) pendingIndex else chIndex.coerceAtLeast(0)
        pendingIndex = ((base + delta) % n + n) % n
        showInfo(pendingIndex)
        handler.removeCallbacks(tuneTask)
        handler.postDelayed(tuneTask, 450)
    }

    /** Teclas numéricas: junta os dígitos e sintoniza o canal com esse número. */
    private fun typeDigit(d: Int) {
        numberBuf = (numberBuf + d).takeLast(4)
        seekOsd.showChannel(numberBuf)
        handler.removeCallbacks(hideOsd)
        handler.removeCallbacks(numberTask)
        handler.postDelayed(numberTask, 1500)
    }

    private fun tuneNumber() {
        val typed = numberBuf.trimStart('0').ifBlank { "0" }
        numberBuf = ""
        seekOsd.hide()
        val list = LiveQueue.entries
        var idx = list.indexOfFirst { it.number?.trimStart('0') == typed }
        if (idx < 0) idx = (typed.toIntOrNull() ?: 0) - 1          // sem números na lista: posição
        if (idx in list.indices) tuneTo(idx) else Toast.makeText(this, "Canal $typed não encontrado", Toast.LENGTH_SHORT).show()
    }

    private val sideOpen get() = ::sidePanel.isInitialized && sidePanel.visibility == View.VISIBLE

    private fun openSide() {
        val list = LiveQueue.entries
        if (list.isEmpty()) return
        groups = listOf("Todos") + list.mapNotNull { it.group }.distinct()
        if (groups.size == 2) groups = listOf("Todos")              // um grupo só: não precisa alternar
        val curGroup = list.getOrNull(chIndex)?.group
        groupIdx = if (groups.size > 1 && curGroup != null) groups.indexOf(curGroup).coerceAtLeast(0) else 0
        view.hideController()
        renderSide()
        sidePanel.visibility = View.VISIBLE
        handler.removeCallbacks(hideInfo)
        showInfo(sticky = true)
    }

    private fun closeSide() {
        sidePanel.visibility = View.GONE
        handler.postDelayed(hideInfo, 1500)
    }

    private fun showNotice(n: Notice) {
        noticeOsd.text = listOf(n.title, n.text).filter { it.isNotBlank() }.joinToString("\n")
        noticeOsd.visibility = View.VISIBLE
        handler.removeCallbacks(hideNotice)
        handler.postDelayed(hideNotice, 8000)
    }

    /** Voltar na TV ao vivo: o primeiro aperto só avisa; o segundo volta para a lista de canais. */
    private fun backToExit() {
        val now = System.currentTimeMillis()
        if (now - lastBackAt <= EXIT_WINDOW_MS) { finish(); return }
        lastBackAt = now
        view.hideController()
        exitHint.visibility = View.VISIBLE
        handler.removeCallbacks(hideExitHint)
        handler.postDelayed(hideExitHint, EXIT_WINDOW_MS)
    }

    /** Monta as linhas do grupo escolhido (com uma janela em volta do canal atual em listas grandes). */
    private fun renderSide() {
        val list = LiveQueue.entries
        val g = groups.getOrNull(groupIdx) ?: "Todos"
        val idxs = list.indices.filter { g == "Todos" || list[it].group == g }
        sideGroup.text = if (groups.size > 1) "◀  $g  ▶   ·  ${idxs.size}" else "Canais  ·  ${idxs.size}"
        sideList.removeAllViews()
        val curPos = idxs.indexOf(chIndex)
        val from = if (idxs.size > 300) ((if (curPos >= 0) curPos else 0) - 100).coerceAtLeast(0) else 0
        var focusRow: View? = null
        for (i in idxs.subList(from, (from + 300).coerceAtMost(idxs.size))) {
            val ch = list[i]
            val isCurrent = i == chIndex
            val num = TextView(this).apply {
                text = LiveQueue.numberOf(i); setTextColor(0xFFFF7A00.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                typeface = Typeface.DEFAULT_BOLD; minWidth = dp(46)
            }
            val logo = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(4), dp(3), dp(4), dp(3))
                background = GradientDrawable().apply { cornerRadius = dp(6).toFloat(); setColor(0xFF1E1E1E.toInt()) }
            }
            ch.logo?.let { url -> imageLoader.enqueue(ImageRequest.Builder(this).data(url).target(logo).build()) }
            val name = TextView(this).apply {
                text = ch.name; setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f); typeface = Typeface.DEFAULT_BOLD
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            }
            val now = TextView(this).apply {
                text = when { isCurrent -> "▶ ASSISTINDO" + (ch.now?.let { "  ·  $it" } ?: ""); else -> ch.now ?: "" }
                setTextColor(if (isCurrent) 0xFFFF7A00.toInt() else 0xFFBBBBBB.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
            }
            val next = TextView(this).apply {
                text = ch.next ?: ""; setTextColor(0xFF8A8A8A.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                visibility = if (ch.next != null) View.VISIBLE else View.GONE
            }
            val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(name); addView(now); addView(next) }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                isFocusable = true
                isClickable = true
                background = StateListDrawable().apply {
                    val on = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(0x33FFFFFF); setStroke(dp(2), 0xFFFF7A00.toInt()) }
                    val off = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(if (isCurrent) 0x26FF7A00 else Color.TRANSPARENT) }
                    addState(intArrayOf(android.R.attr.state_focused), on)
                    addState(intArrayOf(android.R.attr.state_pressed), on)
                    addState(intArrayOf(), off)
                }
                addView(num)
                addView(logo, LinearLayout.LayoutParams(dp(72), dp(40)).apply { marginEnd = dp(12) })
                addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                setOnClickListener { closeSide(); tuneTo(i) }
                setOnFocusChangeListener { _, has -> if (has) showInfo(i, sticky = true) }
            }
            sideList.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4) })
            if (isCurrent || focusRow == null) focusRow = if (isCurrent) row else focusRow ?: row
        }
        focusRow?.let { r -> r.post { r.requestFocus() } }
    }

    /** Teclas da TV ao vivo. Retorna true quando a tecla foi usada. */
    private fun liveKey(event: KeyEvent): Boolean {
        val code = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN
        val first = down && event.repeatCount == 0
        if (sideOpen) {
            when (code) {
                KeyEvent.KEYCODE_BACK -> { if (first) closeSide(); return true }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (first && groups.size > 1) {
                        groupIdx = (groupIdx + (if (code == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1) + groups.size) % groups.size
                        renderSide()
                    }
                    return true
                }
            }
            return false        // ↑/↓/OK seguem para a lista
        }
        if (code == KeyEvent.KEYCODE_BACK) {
            if (first) backToExit()
            return true
        }
        if (view.isControllerFullyVisible) return false
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> { if (down) zap(+1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> { if (down) zap(-1); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (first) { if (LiveQueue.entries.size > 1) openSide() else showInfo() }
                return true
            }
            KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_GUIDE -> { if (first) { if (code == KeyEvent.KEYCODE_GUIDE) openSide() else showInfo() }; return true }
            KeyEvent.KEYCODE_MENU -> { if (first) view.showController(); return true }
            KeyEvent.KEYCODE_LAST_CHANNEL -> { if (first && lastChIndex >= 0) tuneTo(lastChIndex); return true }
        }
        val digit = when (code) {
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> code - KeyEvent.KEYCODE_0
            in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> code - KeyEvent.KEYCODE_NUMPAD_0
            else -> -1
        }
        if (digit >= 0) { if (first) typeDigit(digit); return true }
        return false
    }

    /** Cartões dos episódios da temporada atual (o atual fica marcado). */
    private fun buildEpisodesPanel(cur: Item) {
        val season = episodes.filter { it.seasonId == cur.seasonId }.ifEmpty { episodes }
        episodesTitle.text = listOfNotNull(cur.seriesName, cur.seasonNumber?.let { "Temporada $it" }).joinToString(" · ")
        episodesRow.removeAllViews()
        val w = dp(230)
        for (ep in season) {
            val isCurrent = ep.id == cur.id
            val img = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(0xFF1E1E1E.toInt())
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(v: View, o: android.graphics.Outline) { o.setRoundRect(0, 0, v.width, v.height, dp(8).toFloat()) }
                }
            }
            jf.landscapeImage(ep)?.let { url -> imageLoader.enqueue(ImageRequest.Builder(this).data(url).target(img).build()) }
            val label = TextView(this).apply {
                text = buildString {
                    append("E%02d".format(ep.indexNumber ?: 0))
                    if (isCurrent) append("  ·  ASSISTINDO") else if (Watched.isPlayed(ep)) append("  ·  ✓ visto")
                }
                setTextColor(0xFFFF7A00.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f); typeface = Typeface.DEFAULT_BOLD
                setPadding(0, dp(8), 0, 0)
            }
            val name = TextView(this).apply {
                text = ep.name; setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f); maxLines = 2
            }
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(8), dp(8), dp(8), dp(8))
                isFocusable = true
                isClickable = true
                background = StateListDrawable().apply {
                    val on = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(0x33FFFFFF); setStroke(dp(3), 0xFFFF7A00.toInt()) }
                    val off = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(if (isCurrent) 0x22FF7A00 else Color.TRANSPARENT) }
                    addState(intArrayOf(android.R.attr.state_focused), on)
                    addState(intArrayOf(android.R.attr.state_pressed), on)
                    addState(intArrayOf(), off)
                }
                addView(img, LinearLayout.LayoutParams(w, w * 9 / 16))
                addView(label)
                addView(name, LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT))
                tag = if (isCurrent) "current" else null
                setOnClickListener { if (isCurrent) hideEpisodes() else playEpisode(ep) }
            }
            episodesRow.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(10) })
        }
    }

    private val episodesOpen get() = ::episodesPanel.isInitialized && episodesPanel.visibility == View.VISIBLE

    private fun showEpisodes() {
        if (episodesRow.childCount == 0) return
        view.hideController()
        episodesPanel.visibility = View.VISIBLE
        updateLogo()
        val target = (0 until episodesRow.childCount).map { episodesRow.getChildAt(it) }.firstOrNull { it.tag == "current" }
            ?: episodesRow.getChildAt(0)
        target.post { target.requestFocus() }
    }

    private fun hideEpisodes(showControls: Boolean = false) {
        episodesPanel.visibility = View.GONE
        updateLogo()
        if (showControls) view.showController()
    }

    /** ←/→ com os controles escondidos: recua/avança 10 s (segurando, 30 s por vez). */
    private fun seekBy(forward: Boolean, held: Boolean) {
        val p = player ?: return
        val dur = p.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        val step = if (held) 30_000L else 10_000L
        if (seekTarget < 0) seekOrigin = p.currentPosition
        val base = if (seekTarget >= 0) seekTarget else seekOrigin
        seekTarget = (base + if (forward) step else -step).coerceIn(0L, (dur - 1_000L).coerceAtLeast(0L))
        p.seekTo(seekTarget)
        seekOsd.showSeek(forward, seekTarget, dur.takeIf { it != Long.MAX_VALUE }, seekTarget - seekOrigin)
        peekLogo(1500)
        handler.removeCallbacks(hideOsd); handler.postDelayed(hideOsd, 1500)
        handler.removeCallbacks(seekCommit); handler.postDelayed(seekCommit, 900)
    }

    /** Aviso de pausa (fica na tela enquanto estiver pausado) ou de "continuar" (some sozinho). */
    private fun showPauseOsd(paused: Boolean) {
        val p = player ?: return
        if (!::seekOsd.isInitialized || isLive) return
        handler.removeCallbacks(hideOsd)
        val dur = p.duration.takeIf { it > 0 }
        val (heading, detail) = nowPlayingLabel()
        seekOsd.showPause(paused, p.currentPosition, dur, heading, detail)
        if (!paused) handler.postDelayed(hideOsd, 1200)
    }

    /** ("Série", "T2 · E1 · Nome do episódio") ou ("Filme", null). Antes das informações chegarem, usa o título recebido. */
    private fun nowPlayingLabel(): Pair<String?, String?> {
        val item = current
        if (item != null) {
            if (!item.isEpisode) return item.name to null
            val numbers = listOfNotNull(item.seasonNumber?.let { "T$it" }, item.indexNumber?.let { "E$it" }).joinToString(" · ")
            return (item.seriesName ?: title) to listOf(numbers, item.name).filter { it.isNotBlank() }.joinToString(" · ")
        }
        val parts = title.split(" · ", limit = 2)    // "Série · S01E02 · Nome" (vem de quem abriu o player)
        return parts.first().ifBlank { null } to parts.getOrNull(1)
    }

    private fun togglePause() {
        val p = player ?: return
        p.playWhenReady = !p.playWhenReady
    }

    private fun fmtTime(ms: Long): String {
        val t = ms / 1000
        return if (t >= 3600) "%d:%02d:%02d".format(t / 3600, t / 60 % 60, t % 60) else "%d:%02d".format(t / 60, t % 60)
    }

    /** Player entregue aos controles: ⏮/⏭ trocam de episódio da série. */
    @OptIn(UnstableApi::class)
    private inner class EpisodePlayer(p: Player) : ForwardingPlayer(p) {
        private fun extra(): List<Int> = buildList {
            if (prevEp != null) { add(Player.COMMAND_SEEK_TO_PREVIOUS); add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM) }
            if (next != null) { add(Player.COMMAND_SEEK_TO_NEXT); add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM) }
        }
        override fun getAvailableCommands(): Player.Commands =
            super.getAvailableCommands().buildUpon().addAll(*extra().toIntArray()).build()
        override fun isCommandAvailable(command: Int): Boolean = command in extra() || super.isCommandAvailable(command)
        override fun hasNextMediaItem(): Boolean = next != null || super.hasNextMediaItem()
        override fun hasPreviousMediaItem(): Boolean = prevEp != null || super.hasPreviousMediaItem()
        override fun seekToNext() { next?.let { playEpisode(it) } ?: super.seekToNext() }
        override fun seekToNextMediaItem() { next?.let { playEpisode(it) } ?: super.seekToNextMediaItem() }
        override fun seekToPrevious() { prevEp?.let { playEpisode(it) } ?: super.seekToPrevious() }
        override fun seekToPreviousMediaItem() { prevEp?.let { playEpisode(it) } ?: super.seekToPreviousMediaItem() }
    }

    /** Botões do overlay visíveis agora, na ordem da navegação ←/→. */
    private fun overlayButtons(): List<View> = when {
        ::nextCard.isInitialized && nextCard.visibility == View.VISIBLE -> listOf(nextPlay, nextCancel)
        ::skipButton.isInitialized && skipButton.visibility == View.VISIBLE -> listOf(skipButton)
        else -> emptyList()
    }

    private fun highlight() {
        val buttons = overlayButtons()
        val selIndex = if (buttons.isEmpty()) -1 else overlaySel.coerceIn(0, buttons.lastIndex)
        listOf(skipButton, nextPlay, nextCancel).forEach { b ->
            val sel = buttons.indexOf(b).let { it >= 0 && it == selIndex }
            b.background = pillBg(sel, b.tag == true)
            b.setTextColor(if (sel) Color.BLACK else Color.WHITE)
        }
    }

    private fun skipLabel(type: String) = when (type) {
        "Intro" -> "Pular abertura"
        "Recap" -> "Pular resumo"
        "Preview" -> "Pular prévia"
        "Commercial" -> "Pular comercial"
        else -> "Pular créditos"
    }

    private fun updateOverlays() {
        val p = player ?: return
        if (isLive || !started) return
        val pos = p.currentPosition * TICKS_PER_MS
        val dur = if (p.duration > 0) p.duration * TICKS_PER_MS else current?.runTimeTicks ?: 0L
        val outro = segments.firstOrNull { it.type == "Outro" }
        val nextItem = next

        // Próximo episódio: no início dos créditos ou nos últimos 30 s
        val inNextZone = nextItem != null && !nextDismissed && dur > 0 &&
            (if (outro != null) pos >= outro.startTicks else dur - pos <= 30_000 * TICKS_PER_MS && dur > 5 * 60_000 * TICKS_PER_MS)
        if (inNextZone && nextItem != null) {
            if (nextCard.visibility != View.VISIBLE) {
                nextTitle.text = nextItem.episodeLabel
                nextDeadline = System.currentTimeMillis() + 10_000
                skipButton.visibility = View.GONE
                nextCard.visibility = View.VISIBLE
                overlaySel = 0
                highlight()
            }
            val left = ((nextDeadline - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
            nextCountdown.text = if (p.isPlaying) "Começa em $left s" else "Pausado"
            if (!p.isPlaying) nextDeadline += 400       // pausado: o tempo não corre
            if (left <= 0 && p.isPlaying) playNext()
            return
        } else if (nextCard.visibility == View.VISIBLE) {
            hideNext()                                  // voltou para antes dos créditos
        }

        // Botão "Pular" enquanto estiver dentro de um trecho (para créditos, só se não houver próximo)
        val seg = segments.firstOrNull { s ->
            pos >= s.startTicks && pos < s.endTicks - 1_000 * TICKS_PER_MS &&
                (s.type != "Outro" || nextItem == null || nextDismissed) && s.type != "Unknown"
        }
        if (seg != null) {
            if (activeSkip != seg) {
                activeSkip = seg
                skipButton.text = skipLabel(seg.type)
                skipButton.visibility = View.VISIBLE
                overlaySel = 0
                highlight()
            }
        } else if (activeSkip != null) {
            activeSkip = null
            skipButton.visibility = View.GONE
        }
    }

    private fun hideNext() {
        nextCard.visibility = View.GONE
        nextDeadline = 0
    }

    private fun playNext() {
        val n = next ?: return
        playEpisode(n)
    }

    /** Abre outro episódio no lugar deste (o atual registra onde parou ao fechar). */
    private fun playEpisode(n: Item) {
        next = null
        val label = "${n.seriesName ?: current?.seriesName ?: ""} · ${n.episodeLabel}"
        val resume = if (Watched.isPlayed(n)) 0L else n.userData?.positionTicks ?: 0L
        startActivity(
            Intent(this, PlayerActivity::class.java)
                .putExtra(EXTRA_ID, n.id)
                .putExtra(EXTRA_TITLE, label)
                .putExtra(EXTRA_START_TICKS, resume)
                .putExtra(EXTRA_CONTINUE, true)
                .putExtra(EXTRA_BACKDROP, jf.backdropImage(n, 1280))
                .putExtra(EXTRA_LOGO, jf.logoImage(n, 840))
        )
        finish()
    }

    /* ---------------------- "Você ainda está assistindo?" ---------------------- */

    private fun buildStillWatching(root: FrameLayout) {
        stillCountdown = TextView(this).apply { setTextColor(0xFFBDBDBD.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f) }
        stillYes = pill("Sim, continuar", true).apply { setOnClickListener { hideStillWatching() } }
        stillExit = pill("Sair", false).apply { setOnClickListener { stopForIdle(byUser = true) } }
        stillCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            isClickable = true                       // toques no cartão não passam para o vídeo
            setPadding(dp(24), dp(22), dp(24), dp(22))
            background = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(0xF2121212.toInt()); setStroke(dp(1), 0x33FFFFFF) }
            addView(TextView(this@PlayerActivity).apply {
                text = "VOCÊ AINDA ESTÁ ASSISTINDO?"; setTextColor(0xFFFF7A00.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD; letterSpacing = 0.12f
            })
            addView(TextView(this@PlayerActivity).apply {
                text = "Faz mais de 2 horas que o controle não é usado."
                setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f); typeface = Typeface.DEFAULT_BOLD
                setPadding(0, dp(8), 0, dp(4))
            })
            addView(stillCountdown)
            addView(LinearLayout(this@PlayerActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(16), 0, 0)
                addView(stillYes)
                addView(stillExit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(10) })
            })
        }
        root.addView(stillCard, FrameLayout.LayoutParams(dp(440), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    }

    private fun showStillWatching() {
        view.hideController()
        stillDeadline = SystemClock.elapsedRealtime() + IDLE_ANSWER_MS
        stillSel = 0
        stillCountdown.text = "Se ninguém responder, a reprodução será encerrada em ${IDLE_ANSWER_MS / 1000} s."
        stillCard.visibility = View.VISIBLE
        stillCard.bringToFront()
        highlightStill()
    }

    private fun hideStillWatching() {
        stillCard.visibility = View.GONE
        lastInteractionAt = SystemClock.elapsedRealtime()
    }

    private fun highlightStill() {
        listOf(stillYes, stillExit).forEachIndexed { i, b ->
            b.background = pillBg(i == stillSel, b.tag == true)
            b.setTextColor(if (i == stillSel) Color.BLACK else Color.WHITE)
        }
    }

    /** Cartão aberto: ←/→ escolhe, OK confirma; qualquer outra tecla já mostra que tem alguém ali. */
    private fun stillKey(event: KeyEvent) {
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) return
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                stillSel = if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else 0
                highlightStill()
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BUTTON_A ->
                (if (stillSel == 1) stillExit else stillYes).performClick()
            else -> hideStillWatching()
        }
    }

    /** Ninguém respondeu (ou escolheu Sair): fecha o player, que registra onde parou, e deixa a TV dormir. */
    private fun stopForIdle(byUser: Boolean = false) {
        stillCard.visibility = View.GONE
        handler.removeCallbacks(idleTask)
        player?.pause()
        if (!byUser) Toast.makeText(this, "Reprodução encerrada por inatividade", Toast.LENGTH_LONG).show()
        finish()
    }

    /* ---------------------------- teclas e ciclo de vida ---------------------------- */

    /**
     * Com o botão "Pular" ou o cartão do próximo episódio na tela (e os controles escondidos),
     * OK aciona o botão destacado e ←/→ troca entre "Assistir agora" e "Cancelar".
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN
        if (stillOpen) { stillKey(event); return true }
        if (syncOpen && syncKey(event)) return true
        // Lista de episódios aberta: ↑ ou Voltar fecham (↑ volta aos controles)
        if (episodesOpen) {
            if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_DPAD_UP) {
                if (down && event.repeatCount == 0) hideEpisodes(showControls = code == KeyEvent.KEYCODE_DPAD_UP)
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        // TV ao vivo com cara de TV a cabo (zapping, números, último canal, lista lateral)
        if (isLive && liveKey(event)) return true
        // Controles abertos e ↓ sem mais nada abaixo: abre a lista de episódios (ou de canais)
        if (code == KeyEvent.KEYCODE_DPAD_DOWN && view.isControllerFullyVisible && episodesRow.childCount > 0) {
            val focus = currentFocus
            val below = focus?.let { FocusFinder.getInstance().findNextFocus(window.decorView as ViewGroup, it, View.FOCUS_DOWN) }
            if (below == null || !isInside(below, view)) {
                if (down && event.repeatCount == 0) showEpisodes()
                return true
            }
        }
        val buttons = overlayButtons()
        if (buttons.isNotEmpty() && !view.isControllerFullyVisible) {
            val ok = event.keyCode in listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BUTTON_A)
            val side = event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
            if (ok || (side && buttons.size > 1)) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    if (ok) buttons[overlaySel.coerceIn(0, buttons.lastIndex)].performClick()
                    else { overlaySel = if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else 0; highlight() }
                }
                return true
            }
        }
        // OK com os controles escondidos: pausa/continua com um clique só (↑/↓ abrem os controles)
        if (!isLive && !view.isControllerFullyVisible && code in listOf(
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BUTTON_A)) {
            if (down && event.repeatCount == 0) togglePause()
            return true
        }
        // ←/→ com os controles escondidos: avança/recua o vídeo (filmes e episódios)
        if (!isLive && !view.isControllerFullyVisible && (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT)) {
            if (down) seekBy(forward = code == KeyEvent.KEYCODE_DPAD_RIGHT, held = event.repeatCount > 2)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun isInside(v: View, parent: View): Boolean {
        var cur: View? = v
        while (cur != null) {
            if (cur === parent) return true
            cur = cur.parent as? View
        }
        return false
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS -> { showMenu(); return true }
            KeyEvent.KEYCODE_CAPTIONS -> { showSubtitles(); return true }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> {
                togglePause()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { player?.playWhenReady = true; return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { player?.playWhenReady = false; return true }
        }
        if (!view.isControllerFullyVisible && keyCode in listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)) {
            view.showController()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onPause() {
        super.onPause()
        if (!isLive) player?.pause()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        lastInteractionAt = SystemClock.elapsedRealtime()
    }

    override fun onStart() {
        super.onStart()
        Notices.playerSink = noticeSink
        if (inBackground) {
            handler.removeCallbacks(backgroundLimit)
            // O timer não anda com o aparelho em sono profundo: confere pelo relógio real ao voltar
            if (SystemClock.elapsedRealtime() - backgroundAt >= BACKGROUND_LIMIT_MS) { finish(); return }
            inBackground = false
            if (reportsProgress) { handler.removeCallbacks(progressTask); handler.postDelayed(progressTask, 10_000) }
            lastInteractionAt = SystemClock.elapsedRealtime()   // voltou para a tela: tem alguém olhando
            // Ao vivo foi parado ao sair: sintoniza de novo, já no ponto atual da transmissão
            if (isLive && player != null && currentUrl.isNotEmpty()) {
                userPaused = false
                load(currentUrl, 0, currentIsHls, currentIsHls || currentDirectHls)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // Ao trocar de episódio o player novo já assumiu antes deste parar
        if (Notices.playerSink === noticeSink) Notices.playerSink = null
        if (isFinishing) { release(); return }
        // Fire TV desligado / Home: o ao vivo não pode continuar tocando (e baixando) com a tela apagada
        inBackground = true
        if (isLive) {
            handler.removeCallbacks(stallTask)
            player?.stop()
        } else player?.pause()
        // Fora da tela não manda mais progresso: um último "pausado" e silêncio. Assim o Jellyfin
        // encerra a sessão sozinho (~5 min sem notícias) em vez de mostrar o aparelho ativo para sempre.
        handler.removeCallbacks(progressTask)
        if (reportsProgress) report { id, ticks, _ -> jf.reportProgress(id, ticks, true, method, playSession) }
        // Muito tempo fora da tela (Fire TV desligado): fecha o player e avisa o servidor que parou
        backgroundAt = SystemClock.elapsedRealtime()
        handler.removeCallbacks(backgroundLimit)
        handler.postDelayed(backgroundLimit, BACKGROUND_LIMIT_MS)
    }

    override fun onDestroy() {
        release()
        super.onDestroy()
    }

    private fun release() {
        val p = player ?: return
        handler.removeCallbacks(progressTask)
        handler.removeCallbacks(segmentTask)
        handler.removeCallbacks(stallTask)
        handler.removeCallbacks(startTimeout)
        handler.removeCallbacks(liveWatchdog)
        handler.removeCallbacks(seekCommit)
        handler.removeCallbacks(hideOsd)
        handler.removeCallbacks(hideInfo)
        handler.removeCallbacks(tuneTask)
        handler.removeCallbacks(hideSync)
        handler.removeCallbacks(resyncSubs)
        handler.removeCallbacks(numberTask)
        handler.removeCallbacks(endLogoPeek)
        handler.removeCallbacks(hideExitHint)
        handler.removeCallbacks(hideNotice)
        handler.removeCallbacks(idleTask)
        handler.removeCallbacks(backgroundLimit)
        if (started && !isLive) {
            val id = itemId
            val posMs = p.currentPosition
            val durMs = p.duration.takeIf { it > 0 } ?: ((current?.runTimeTicks ?: 0L) / TICKS_PER_MS)
            val outro = segments.firstOrNull { it.type == "Outro" }
            // Terminou de verdade: chegou ao fim, entrou nos créditos ou passou de 90%
            val finished = endedNaturally || (durMs > 0 && posMs >= durMs * 0.9) ||
                (outro != null && posMs * TICKS_PER_MS >= outro.startTicks)
            if (finished && id != null) Watched.markLocal(id)
            val ticks = posMs * TICKS_PER_MS
            App.scope.launch {
                if (id != null) {
                    runCatching { jf.reportStopped(id, ticks, method, playSession) }
                    // O Jellyfin nem sempre marca como visto pelo "parou no fim"; marcamos nós mesmos
                    if (finished) runCatching { jf.setPlayed(id, true) }
                }
                withContext(Dispatchers.Main) { PlaybackEvents.playerClosed() }
            }
        }
        liveTune++
        reportLiveStop()
        liveStreamId?.let(::closeLive)
        p.removeListener(listener)
        p.release()
        player = null
    }
}
