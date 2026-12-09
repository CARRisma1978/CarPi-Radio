package io.github.carrisma1978.carpiradio.dab

/** One DAB audio service found by the DAB scan. */
data class DabStation(
    val channel: String,     // e.g. "12C"
    val freqHz: Int,
    val sid: Int,            // service identifier, e.g. 0xC460
    val name: String,
    val ensemble: String,
) {
    fun encode() = listOf(channel, freqHz, Integer.toHexString(sid), clean(name), clean(ensemble)).joinToString("|")

    companion object {
        private fun clean(s: String) = s.replace("|", " ").replace(";", " ")
        fun decode(e: String): DabStation? {
            val p = e.split("|")
            return if (p.size < 5) null else try {
                DabStation(p[0], p[1].toInt(), p[2].toInt(16), p[3], p[4])
            } catch (_: Exception) { null }
        }
    }
}
