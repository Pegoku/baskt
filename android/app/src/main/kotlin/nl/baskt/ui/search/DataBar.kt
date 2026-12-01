package nl.baskt.ui.search

import androidx.camera.core.ImageProxy
import zxingcpp.BarcodeReader

/**
 * GS1 DataBar has no ML Kit format, so it gets its own number next to the [com.google.mlkit.vision.barcode.common.Barcode]
 * FORMAT_ constants. Albert Heijn prints DataBar Expanded on the labels of meat weighed in the store: `(01)GTIN(17)date`
 * under bars that look like GS1-128 but are not.
 */
const val FORMAT_GS1_DATABAR = 0x10000

/** A DataBar read: its GS1 element string and its corners in the upright image (x, y pairs). */
internal class DataBarRead(val raw: String, val points: FloatArray)

private val FIXED_TWO = setOf("00", "01", "02", "11", "12", "13", "15", "16", "17", "20")

/**
 * ZXing's DataBar text as a GS1 element string, like the one ML Kit gives for GS1-128: `(01)…(17)…` loses its
 * brackets, and a variable-length field that is not last ends in a group separator. DataBar Omnidirectional reads as
 * the bare 14-digit GTIN, which becomes `01` + GTIN.
 */
internal fun dataBarElementString(text: String): String? {
    val trimmed = text.trim()
    if (trimmed.length == 14 && trimmed.all { it.isDigit() }) return "01$trimmed"
    if (!trimmed.startsWith("(")) return null
    val fields = Regex("""\((\d{2,4})\)([^()\s]*)""").findAll(trimmed).map { it.groupValues[1] to it.groupValues[2] }.toList()
    if (fields.isEmpty() || fields.sumOf { it.first.length + it.second.length + 2 } != trimmed.length) return null
    return buildString {
        fields.forEachIndexed { index, (ai, value) ->
            append(ai).append(value)
            val fixed = ai in FIXED_TWO || (ai.length == 4 && ai.take(2) in setOf("31", "32", "33", "34", "35", "36"))
            if (!fixed && index < fields.lastIndex) append('\u001d')
        }
    }
}

/**
 * Reads GS1 DataBar with zxing-cpp, which copes with the curved, shiny labels on meat trays (ZXing's Java reader
 * does not). One per camera, used from its analysis thread only.
 */
internal class DataBarReader {
    private val reader = BarcodeReader(BarcodeReader.Options().apply {
        formats = setOf(BarcodeReader.Format.DATA_BAR)
        textMode = BarcodeReader.TextMode.HRI
        tryHarder = true
        tryRotate = false
        tryInvert = false
    })

    /** The DataBar in [image], with its corners in the upright picture (as the shopper holds the phone). */
    fun read(image: ImageProxy): DataBarRead? {
        val result = reader.read(image).firstOrNull() ?: return null
        val raw = dataBarElementString(result.text ?: return null) ?: return null
        val corners = result.position.let { listOf(it.topLeft, it.topRight, it.bottomRight, it.bottomLeft) }
        return DataBarRead(raw, corners.flatMap { listOf(it.x.toFloat(), it.y.toFloat()) }.toFloatArray())
    }
}
