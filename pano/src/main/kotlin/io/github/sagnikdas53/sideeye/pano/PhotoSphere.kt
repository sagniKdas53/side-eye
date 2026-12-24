package io.github.sagnikdas53.sideeye.pano

import java.io.ByteArrayOutputStream

/**
 * Marks a JPEG as a panorama, so viewers can show it as one you look around in. Gallery apps know only level
 * panoramas, so a vertical one is marked for this app alone and looks like a normal tall picture elsewhere.
 */
object PhotoSphere {
    /** How a picture lies on the sphere. For [vertical], [area] is the picture lying on its side. See [LYING]. */
    data class Placement(val area: PanoramaArea, val vertical: Boolean)

    /** Enough of the start of a file for [read]. */
    const val HEAD_BYTES = 256 * 1024

    private const val HEADER = "http://ns.adobe.com/xap/1.0/\u0000"
    private const val LEVEL = "GPano"
    private const val UPRIGHT = "SideEyeVertical"

    fun tag(jpeg: ByteArray, area: PanoramaArea, vertical: Boolean = false): ByteArray {
        require(jpeg.size > 2 && jpeg[0] == 0xFF.toByte() && jpeg[1] == 0xD8.toByte()) { "Not a JPEG" }
        val body = (HEADER + xmp(area, vertical)).toByteArray(Charsets.UTF_8)
        val length = body.size + 2
        val out = ByteArrayOutputStream(jpeg.size + length + 2)
        out.write(jpeg, 0, 2)
        out.write(byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (length shr 8).toByte(), length.toByte()))
        out.write(body)
        out.write(jpeg, 2, jpeg.size - 2)
        return out.toByteArray()
    }

    private fun xmp(area: PanoramaArea, vertical: Boolean): String {
        // Viewers expect the picture not to run past the right edge of the sphere, so centre one that would.
        val left = if (area.left + area.width > area.fullWidth) (area.fullWidth - area.width) / 2 else area.left
        val prefix = if (vertical) UPRIGHT else LEVEL
        val space = if (vertical) "https://github.com/sagniKdas53/side-eye/vertical/" else "http://ns.google.com/photos/1.0/panorama/"
        val values = listOf(
            "ProjectionType" to "equirectangular",
            "UsePanoramaViewer" to "True",
            "FullPanoWidthPixels" to area.fullWidth,
            "FullPanoHeightPixels" to area.fullHeight,
            "CroppedAreaImageWidthPixels" to area.width,
            "CroppedAreaImageHeightPixels" to area.height,
            "CroppedAreaLeftPixels" to left,
            "CroppedAreaTopPixels" to area.top,
        ).joinToString(" ") { (name, value) -> "$prefix:$name=\"$value\"" }
        return "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"><rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">" +
            "<rdf:Description rdf:about=\"\" xmlns:$prefix=\"$space\" $values/>" +
            "</rdf:RDF></x:xmpmeta>"
    }

    /**
     * Where a [width] by [height] picture lies on the sphere, from the [head] of its file. Without a mark, a
     * picture twice as wide as tall is taken for a whole sphere. Null if it does not look like a panorama.
     */
    fun read(head: ByteArray, width: Int, height: Int): Placement? {
        val text = String(head, Charsets.ISO_8859_1)
        for (prefix in listOf(UPRIGHT, LEVEL)) {
            // Some apps write each value as an attribute, and others as an element.
            fun value(name: String) =
                Regex("$prefix:$name(?:=[\"']|>)\\s*(\\d{1,6})").find(text)?.groupValues?.get(1)?.toInt()
            val fullWidth = value("FullPanoWidthPixels") ?: continue
            val area = PanoramaArea(
                fullWidth, value("CroppedAreaLeftPixels") ?: 0, value("CroppedAreaTopPixels") ?: 0,
                value("CroppedAreaImageWidthPixels") ?: continue, value("CroppedAreaImageHeightPixels") ?: continue,
            )
            val fits = area.width in 1..fullWidth && area.height in 1..area.fullHeight && area.top + area.height <= area.fullHeight + 1
            if (fits) return Placement(area, prefix == UPRIGHT)
        }
        val whole = height > 0 && width in 2 * height - 4..2 * height + 4
        return if (whole) Placement(PanoramaArea(2 * height, 0, 0, 2 * height, height), false) else null
    }
}
