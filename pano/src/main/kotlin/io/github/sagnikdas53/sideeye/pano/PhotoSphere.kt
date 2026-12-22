package io.github.sagnikdas53.sideeye.pano

import java.io.ByteArrayOutputStream

/** Marks a JPEG as a panorama, so gallery apps can show it as one you look around in. */
object PhotoSphere {
    private const val HEADER = "http://ns.adobe.com/xap/1.0/\u0000"

    fun tag(jpeg: ByteArray, area: PanoramaArea): ByteArray {
        require(jpeg.size > 2 && jpeg[0] == 0xFF.toByte() && jpeg[1] == 0xD8.toByte()) { "Not a JPEG" }
        val body = (HEADER + xmp(area)).toByteArray(Charsets.UTF_8)
        val length = body.size + 2
        val out = ByteArrayOutputStream(jpeg.size + length + 2)
        out.write(jpeg, 0, 2)
        out.write(byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (length shr 8).toByte(), length.toByte()))
        out.write(body)
        out.write(jpeg, 2, jpeg.size - 2)
        return out.toByteArray()
    }

    private fun xmp(area: PanoramaArea): String {
        // Viewers expect the picture not to run past the right edge of the sphere, so centre one that would.
        val left = if (area.left + area.width > area.fullWidth) (area.fullWidth - area.width) / 2 else area.left
        val values = listOf(
            "ProjectionType" to "equirectangular",
            "UsePanoramaViewer" to "True",
            "FullPanoWidthPixels" to area.fullWidth,
            "FullPanoHeightPixels" to area.fullHeight,
            "CroppedAreaImageWidthPixels" to area.width,
            "CroppedAreaImageHeightPixels" to area.height,
            "CroppedAreaLeftPixels" to left,
            "CroppedAreaTopPixels" to area.top,
        ).joinToString(" ") { (name, value) -> "GPano:$name=\"$value\"" }
        return "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"><rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">" +
            "<rdf:Description rdf:about=\"\" xmlns:GPano=\"http://ns.google.com/photos/1.0/panorama/\" $values/>" +
            "</rdf:RDF></x:xmpmeta>"
    }
}
