package com.pecbox.streambox.player

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import coil.imageLoader
import coil.request.Disposable
import coil.request.ImageRequest

/**
 * Tela de carregamento do player: o fundo (wallpaper) do filme ou da série escurecido e o logo pulsando
 * no centro, no lugar da tela preta com a bolinha girando. Só aparece quando há logo; some com fade
 * quando o primeiro quadro do vídeo aparece.
 */
class LoadingCover(context: Context) : FrameLayout(context) {

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private val backdrop = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; alpha = 0f }
    private val logo = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
    private var pulse: ObjectAnimator? = null
    private val requests = mutableListOf<Disposable>()
    private var logoUrl: String? = null
    private var done = false

    /** true enquanto a capa está (ou vai ficar) na tela: o player não mostra a bolinha por cima. */
    var covering = false
        private set

    init {
        visibility = View.GONE
        isClickable = false
        setBackgroundColor(Color.BLACK)
        addView(backdrop, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        // escurece o fundo para o logo ficar legível (mais escuro nas bordas)
        addView(View(context).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xB3000000.toInt(), 0x80000000.toInt(), 0xCC000000.toInt()))
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(logo, LayoutParams(dp(420), dp(170), Gravity.CENTER))
    }

    /** Começa a carregar fundo e logo; aparece quando o logo estiver pronto. Sem logo, não aparece. */
    fun show(backdropUrl: String?, logoUrl: String?) {
        if (done || logoUrl.isNullOrBlank() || logoUrl == this.logoUrl) return
        this.logoUrl = logoUrl
        covering = true
        val loader = context.imageLoader
        requests += loader.enqueue(
            ImageRequest.Builder(context).data(logoUrl).size(dp(420), dp(170))
                .target(
                    onSuccess = { if (!done) { logo.setImageDrawable(it); appear() } },
                    onError = { if (!done && logo.drawable == null) { covering = false; onGone?.invoke() } },
                ).build()
        )
        if (!backdropUrl.isNullOrBlank()) requests += loader.enqueue(
            ImageRequest.Builder(context).data(backdropUrl)
                .target(onSuccess = { if (!done) { backdrop.setImageDrawable(it); backdrop.animate().alpha(1f).setDuration(350).start() } })
                .build()
        )
    }

    /** Chamado quando a capa desiste (logo não carregou) ou some: o player volta a mostrar a bolinha. */
    var onGone: (() -> Unit)? = null

    private fun appear() {
        if (visibility == View.VISIBLE) return
        alpha = 0f
        visibility = View.VISIBLE
        animate().alpha(1f).setDuration(250).start()
        pulse = ObjectAnimator.ofPropertyValuesHolder(
            logo,
            PropertyValuesHolder.ofFloat(View.ALPHA, 1f, 0.45f),
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 0.94f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 0.94f),
        ).apply {
            duration = 1100
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    /** O vídeo começou: some com fade e não volta mais neste episódio. */
    fun dismiss() {
        if (done) return
        done = true
        covering = false
        requests.forEach { it.dispose() }
        requests.clear()
        if (visibility != View.VISIBLE) { onGone?.invoke(); return }
        animate().cancel()
        animate().alpha(0f).setDuration(400).withEndAction {
            pulse?.cancel(); pulse = null
            visibility = View.GONE
            onGone?.invoke()
        }.start()
    }
}
