package io.github.yuroyami.imagekodec

/** Small ICC version 2 profiles built tag by tag, of any device class, data colour space and connection space. */
internal object ProfileFixtures {

    private fun u32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun fixed(v: Double) = u32(kotlin.math.round(v * 65536.0).toInt())
    private fun text(s: String) = s.encodeToByteArray()
    private fun xyz(vararg v: Double) = v.fold(text("XYZ ") + ByteArray(4)) { acc, x -> acc + fixed(x) }

    /** A curveType of one u8Fixed8 [gamma]. */
    private fun curve(gamma: Double) = text("curv") + ByteArray(4) + u32(1) + u32((gamma * 256).toInt() shl 16)

    private fun build(space: String, tags: List<Pair<String, ByteArray>>, pcs: String = "XYZ ", deviceClass: String = "mntr"): ByteArray {
        var at = 132 + 12 * tags.size
        var table = u32(tags.size)
        var data = ByteArray(0)
        for ((name, body) in tags) {
            table += text(name) + u32(at) + u32(body.size)
            data += body
            at += body.size
        }
        return u32(at) + ByteArray(4) + u32(0x02400000) + text(deviceClass) + text(space) + text(pcs) + ByteArray(12) + text("acsp") +
            ByteArray(28) + fixed(0.9642) + fixed(1.0) + fixed(0.8249) + ByteArray(48) + table + data
    }

    private fun matrixTags(gamma: Double): List<Pair<String, ByteArray>> = listOf(
        "rXYZ" to xyz(0.4360, 0.2225, 0.0139), "gXYZ" to xyz(0.3851, 0.7169, 0.0971), "bXYZ" to xyz(0.1431, 0.0606, 0.7141),
        "rTRC" to curve(gamma), "gTRC" to curve(gamma), "bTRC" to curve(gamma),
    )

    /** sRGB's primaries with a plain [gamma]. */
    fun rgb(gamma: Double, deviceClass: String = "mntr"): ByteArray = build("RGB ", matrixTags(gamma), deviceClass = deviceClass)

    fun gray(gamma: Double): ByteArray = build("GRAY", listOf("wtpt" to xyz(0.9642, 1.0, 0.8249), "kTRC" to curve(gamma)))

    /** [rgb] with an A2B0 table beside its matrix; nothing reads the table's contents. */
    fun rgbWithTable(gamma: Double): ByteArray = build("RGB ", matrixTags(gamma) + ("A2B0" to text("mft1") + ByteArray(44)))

    /** An RGB profile of tables alone whose connection space is Lab, as scanners and printers have. */
    fun rgbLab(): ByteArray = build("RGB ", listOf("A2B0" to text("mft1") + ByteArray(44)), pcs = "Lab ", deviceClass = "scnr")

    fun grayLab(gamma: Double): ByteArray = build("GRAY", listOf("kTRC" to curve(gamma)), pcs = "Lab ")

    fun cmyk(): ByteArray = build("CMYK", listOf("A2B0" to text("mft1") + ByteArray(44)), pcs = "Lab ", deviceClass = "prtr")
}
