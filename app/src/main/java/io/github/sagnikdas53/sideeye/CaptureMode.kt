package io.github.sagnikdas53.sideeye

import io.github.sagnikdas53.sideeye.pano.Panorama
import io.github.sagnikdas53.sideeye.pano.PanoramaArea
import io.github.sagnikdas53.sideeye.pano.ShotPlan
import io.github.sagnikdas53.sideeye.pano.Target

/** What kind of panorama to take. */
enum class CaptureMode(val button: Int, val hint: Int) {
    HORIZONTAL(R.id.horizontal, R.string.hint_horizontal),
    VERTICAL(R.id.vertical, R.string.hint_vertical),
    SPHERE(R.id.sphere, R.string.hint_sphere);

    /** Where to take shots, for a lens that sees this far across and up on the upright phone. */
    fun targets(across: Double, tall: Double): List<Target> = when (this) {
        HORIZONTAL -> ShotPlan.horizontal(across)
        VERTICAL -> ShotPlan.vertical(tall)
        SPHERE -> ShotPlan.sphere(across, tall)
    }

    /** The part to keep. The ragged edges of a single row or column of shots are cut off. */
    fun area(panorama: Panorama, fullWidth: Int): PanoramaArea = when (this) {
        HORIZONTAL -> panorama.trimmedArea(fullWidth)
        VERTICAL -> panorama.trimmedArea(fullWidth, halfway = true)
        SPHERE -> panorama.area(fullWidth)
    }
}
