package io.github.yuroyami.imagekodec

import java.io.ByteArrayOutputStream
import java.lang.management.ManagementFactory
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A conversion through an ICC profile reads the profile's table once and then allocates its result
 * and little more (#269). It read the table four times and made arrays for every pixel, which a
 * small image with a large profile and a large image both paid for. The JVM counts the bytes each
 * thread allocates, so this measures instead of trusting the code.
 */
class IccAllocationTest {

    private fun allocated(block: () -> Unit): Long {
        val bean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val id = Thread.currentThread().id
        val before = bean.getThreadAllocatedBytes(id)
        block()
        return bean.getThreadAllocatedBytes(id) - before
    }

    /** A v2 RGB printer profile whose A2B0 is a `lut16Type` of [grid] points a side and curves of [entries], with a Lab PCS. */
    private fun tableProfile(grid: Int, entries: Int): ByteArray {
        val out = ByteArrayOutputStream()
        fun put(v: Int, bytes: Int) {
            for (i in bytes - 1 downTo 0) out.write(v ushr (8 * i))
        }
        fun text(s: String) = out.write(s.encodeToByteArray())
        val tag = 52 + 2 * (6 * entries + 3 * grid * grid * grid)
        put(144 + tag, 4); put(0, 4); put(0x02400000, 4)
        text("prtrRGB Lab "); put(0, 4); put(0, 4); put(0, 4)
        text("acsp"); repeat(7) { put(0, 4) }
        for (v in doubleArrayOf(0.9642, 1.0, 0.8249)) put(Math.round(v * 65536).toInt(), 4)
        repeat(12) { put(0, 4) }
        put(1, 4); text("A2B0"); put(144, 4); put(tag, 4)
        text("mft2"); put(0, 4); put(3, 1); put(3, 1); put(grid, 1); put(0, 1)
        for (i in 0 until 9) put(if (i % 4 == 0) 65536 else 0, 4)
        put(entries, 2); put(entries, 2)
        fun curves() = repeat(3) { for (i in 0 until entries) put(i * 65535 / (entries - 1), 2) }
        curves()
        for (i in 0 until 3 * grid * grid * grid) put((i * 7919) and 0x7FFF, 2)
        curves()
        return out.toByteArray()
    }

    @Test
    fun aSmallImageReadsALargeTableOnce() {
        val icc = tableProfile(60, 4096)
        val png = ImageKodec.encodePng(KiteBitmap(1, 1, intArrayOf(-1)), ImageMetadata(icc = icc))
        val target = ColorTarget.Srgb()
        ImageKodec.decode(png, colorTarget = target) // The curve of sRGB is made once for all conversions.
        val bytes = allocated { ImageKodec.decode(png, colorTarget = target) }
        // Inflating the profile makes most of these, and the inflater grows its buffer by doubling.
        assertTrue(bytes < 6_000_000, "one pixel with a profile of ${icc.size} bytes allocates $bytes bytes")
        // A probe inflates the same profile, so the rest is the conversion: one table, as large as the profile.
        val conversion = bytes - allocated { ImageKodec.probe(png) }
        assertTrue(conversion < 2 * icc.size, "converting one pixel with a profile of ${icc.size} bytes allocates $conversion bytes")
    }

    @Test
    fun aPixelAllocatesNothing() {
        val n = 512
        val random = Random(269)
        val noise = KiteBitmap(n, n, IntArray(n * n) { random.nextInt() })
        val gray = KiteBitmap(n, n, IntArray(n * n) { (0xFF shl 24) or random.nextInt(256) * 0x010101 })
        val wide = KiteBitmap16(n, n, 3, ShortArray(n * n * 3) { random.nextInt().toShort() })
        val wideGray = KiteBitmap16(n, n, 1, ShortArray(n * n) { random.nextInt().toShort() })
        val ink = ByteArray(n * n * 4) { random.nextInt().toByte() }
        val wideInk = ShortArray(n * n * 4) { random.nextInt().toShort() }
        val table = ColorProfile(icc = tableProfile(9, 256))
        val cmyk = listOf("mft2" to ColorConversionTest().cmykV2, "mAB" to ColorConversionTest().cmykV4)
        val matrix = ColorProfile(icc = IccProfiles.displayP3)
        val grayTable = ColorProfile(icc = IccProfiles.halvingTables(listOf("A2B0"), gray = true, version4 = false))
        val cases = ArrayList<Triple<String, Long, () -> Any>>()
        fun case(name: String, bytesAPixel: Int, convert: () -> Any) {
            cases += Triple(name, n.toLong() * n * bytesAPixel, convert)
        }
        case("RGB table, 8 bits", 4) { ImageKodec.convertToSrgb(noise, table) }
        case("RGB table, 16 bits", 6) { ImageKodec.convertToSrgb(wide, table) }
        case("matrix, 8 bits", 4) { ImageKodec.convertToSrgb(noise, matrix) }
        case("matrix, 16 bits", 6) { ImageKodec.convertToSrgb(wide, matrix) }
        case("gray table, 8 bits", 4) { ImageKodec.convertToSrgb(gray, grayTable) }
        case("gray table, 16 bits", 2) { ImageKodec.convertToSrgb(wideGray, grayTable) }
        for ((name, icc) in cmyk) {
            case("CMYK $name, 8 bits", 4) { assertNotNull(ImageKodec.convertCmykToSrgb(n, n, ink, ColorProfile(icc = icc))) }
            case("CMYK $name, 16 bits", 6) { assertNotNull(ImageKodec.convertCmykToSrgb(n, n, wideInk, ColorProfile(icc = icc))) }
        }
        for ((name, result, convert) in cases) {
            convert()
            val bytes = allocated { convert() }
            // The cache of 65,536 colours takes 512 KB, and one object a pixel at least 4 MB.
            assertTrue(bytes < result + 1_000_000, "$name allocates $bytes bytes for a result of $result")
        }
    }
}
