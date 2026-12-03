package ie.klatt.vesta

import kotlin.math.pow
import kotlin.math.roundToInt

/** The perceptual blind scale used by the Hestia dashboard and Vesta iOS. */
internal object HestiaBlindPosition {
    private const val VisibleWire = 10.0
    private const val OpenWire = 99.0
    private const val WireSpan = OpenWire - VisibleWire
    private const val Exponent = 1.4

    fun percent(value: Int): Int {
        val wire = value.coerceIn(0, OpenWire.toInt())
        if (wire == 0) return 0
        val fraction = ((wire - VisibleWire) / WireSpan).coerceIn(0.0, 1.0)
        return (1 + 99 * fraction.pow(Exponent)).roundToInt()
    }

    fun wireValue(percent: Int): Int {
        val position = percent.coerceIn(0, 100)
        return when (position) {
            0 -> 0
            1 -> VisibleWire.toInt()
            else -> (VisibleWire + WireSpan * ((position - 1) / 99.0).pow(1 / Exponent)).roundToInt()
        }
    }
}
