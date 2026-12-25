package io.github.sagnikdas53.sideeye

import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import java.util.concurrent.atomic.AtomicInteger

/** Lists the steps of joining, with a bar for the current one and a clock that shows the app is still at work. */
class JoinProgressView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {
    private val steps: TextView
    private val bar: ProgressBar
    private val clock: TextView
    private val newest = AtomicInteger(-1) // The step times 1000, plus thousandths of it that are done.
    private var startedMs = 0L

    init {
        orientation = VERTICAL
        LayoutInflater.from(context).inflate(R.layout.join_progress, this)
        steps = findViewById(R.id.steps)
        bar = findViewById(R.id.bar)
        clock = findViewById(R.id.clock)
    }

    fun start() {
        newest.set(0)
        startedMs = System.currentTimeMillis()
        removeCallbacks(tick)
        refresh()
        tick.run()
    }

    /** May be called from any thread, as often as needed. */
    fun report(step: JoinStep, part: Float) {
        val now = step.ordinal * 1000 + (part * 999).toInt().coerceIn(0, 999)
        // Several threads report, so an older value can arrive late. Never go back.
        if (newest.getAndUpdate { maxOf(it, now) } < now) post(refresh)
    }

    fun stop() = removeCallbacks(tick)

    private val refresh = Runnable { refresh() }

    private fun refresh() {
        val value = newest.get()
        val current = value / 1000
        steps.text = JoinStep.entries.joinToString("\n") { step ->
            val mark = when {
                step.ordinal < current -> "\u2713"
                step.ordinal == current -> "\u25B6"
                else -> "\u25CB"
            }
            val percent = if (step.ordinal == current) "  ${value % 1000 / 10}%" else ""
            "$mark  ${context.getString(step.label)}$percent"
        }
        bar.progress = value % 1000
    }

    private val tick = object : Runnable {
        override fun run() {
            val seconds = (System.currentTimeMillis() - startedMs) / 1000
            clock.text = context.getString(R.string.working_for, seconds / 60, seconds % 60)
            postDelayed(this, 1000)
        }
    }
}
