package io.github.sagnikdas53.sideeye

import java.util.Locale

/** The ways to get both pictures, best first. */
enum class Method(val label: String, val together: Boolean) {
    COMBINED("Both lenses through one combined camera", true),
    SEPARATE("Both cameras open at once", true),
    ZOOM("One camera, zooming out between shots", false),
    REOPEN("One camera after the other", false),
}

data class Attempt(
    val method: Method,
    val cameras: String,
    val worked: Boolean,
    val detail: String,
    val gapMs: Double? = null,
)

data class Report(
    val device: String,
    val lenses: List<Lens>,
    val concurrentIds: Set<Set<String>>,
    val attempts: List<Attempt>,
    val savedTo: String? = null,
) {
    val best: Attempt? get() = attempts.filter { it.worked }.minWithOrNull(PREFERENCE)

    val verdict: String get() {
        val best = best
            ?: return "This app could not take a picture with both cameras. The report below shows where it stopped."
        val gap = best.gapMs?.let(::formatGap)
        return if (best.method.together) {
            "Yes. Your phone lets this app use the 0.6x and 1x cameras at the same time." +
                (gap?.let { " The two pictures were taken $it apart." } ?: "")
        } else {
            "Not at the same time. The app can take the 0.6x and 1x pictures one after the other" +
                (gap?.let { ", $it apart." } ?: ".")
        }
    }

    fun text(): String = buildString {
        appendLine("Side Eye camera report")
        appendLine(device)
        appendLine()
        appendLine(verdict)
        savedTo?.let { appendLine("Photos saved to $it") }
        appendLine()
        appendLine("CAMERAS")
        lenses.forEach { appendLine(describe(it)) }
        if (lenses.isEmpty()) appendLine("None found")
        appendLine()
        appendLine("Pairs Android says can run together: " +
            concurrentIds.joinToString { it.sorted().joinToString("+") }.ifEmpty { "none" })
        appendLine()
        appendLine("TESTS")
        attempts.forEach {
            appendLine("${if (it.worked) "[OK]" else "[NO]"} ${it.method.label} (${it.cameras})")
            appendLine("     ${it.detail}" + (it.gapMs?.let { gap -> ", ${formatGap(gap)} apart" } ?: ""))
        }
        if (attempts.isEmpty()) appendLine("None run, because no 0.6x camera is visible to this app")
    }

    private fun describe(lens: Lens) = buildString {
        append("#${lens.id} ${if (lens.isRear) "rear" else "front"}")
        append(String.format(Locale.US, ", %.0f mm equiv (%.2f mm)", lens.equivalentMm, lens.focalMm))
        append(", ${lens.largest ?: "no photo sizes"}, ${lens.access.label}")
        if (lens.physicalIds.isNotEmpty()) append(", combines ${lens.physicalIds.sorted().joinToString("+")}")
        if (lens.minZoom < 1f) append(String.format(Locale.US, ", zooms out to %.2fx", lens.minZoom))
        if (!lens.takesPhotos) append(", not a photo camera")
        lens.processing?.let { append("\n     ${it.describe()}") }
    }

    companion object {
        /**
         * Together beats one after the other, then the smaller time gap wins. A combined camera comes last of
         * the ways that work together: the POCO F5's one crops the 0.6x picture to the 1x view.
         */
        val PREFERENCE: Comparator<Attempt> =
            compareBy({ !it.method.together }, { it.method == Method.COMBINED }, { it.gapMs ?: Double.MAX_VALUE })

        fun formatGap(ms: Double): String =
            if (ms < 1000) String.format(Locale.US, "%.1f ms", ms) else String.format(Locale.US, "%.1f s", ms / 1000)
    }
}
