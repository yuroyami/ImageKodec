package io.github.yuroyami.imagekodec

/**
 * What [ImageKodec.decodePartial] read of a file that may be damaged.
 *
 * @property bitmap the picture at its full size. Pixels that could not be read are fully transparent.
 * @property damage the first fault in the pixel data, or null when none was found. For most of them
 *   [ImageKodec.decode] throws, but it accepts a run-length BMP that stops before its picture is complete, for one.
 *   A chunk with a wrong checksum before the pixel data of a PNG counts too, as it may have held the
 *   transparency: the picture can then be opaque where the whole file is not, also in its readable rows.
 */
public class PartialImage internal constructor(
    public val bitmap: KiteBitmap,
    public val damage: ImageDecodeException?,
    private val rows: BooleanArray?,
) {
    /** How many rows of [bitmap] were read whole. */
    public val readableRows: Int get() = rows?.count { it } ?: bitmap.height

    /**
     * Whether row [y] of [bitmap], counted from the top, was read whole. The readable rows of a cut
     * file are the first ones, but the last ones in most BMP files, whose rows go up, and every
     * second, fourth or eighth one in an interlaced PNG or GIF.
     *
     * A PNG that lost a whole chunk of its pixel data, with the chunks around it unharmed, shows no place for
     * the loss. It has a [damage], but some of its readable rows can be wrong.
     *
     * @throws IllegalArgumentException if the picture has no row [y]
     */
    @Throws(IllegalArgumentException::class)
    public fun isRowReadable(y: Int): Boolean {
        require(y in 0 until bitmap.height) { "row $y of a picture of ${bitmap.height} rows" }
        return rows == null || rows[y]
    }

    override fun toString(): String =
        "PartialImage(${bitmap.width}x${bitmap.height}, $readableRows rows readable, damage=${damage?.message})"
}
