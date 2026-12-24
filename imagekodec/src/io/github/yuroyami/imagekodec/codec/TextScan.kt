package io.github.yuroyami.imagekodec.codec

/**
 * Hands [action] the start and end of each stretch of [text] that starts with [open] and runs to the
 * next [close], in order. [opens] refuses an [open] by the index after it. With no [close] left the
 * scan ends, so hostile XMP is read once, where a lazy regex reads the rest again from every [open].
 */
internal inline fun forEachSpan(
    text: String, open: String, close: String, opens: (after: Int) -> Boolean = { true }, action: (start: Int, end: Int) -> Unit,
) {
    var at = text.indexOf(open)
    while (at >= 0) {
        var next = at + open.length
        if (opens(next)) {
            val stop = text.indexOf(close, next)
            if (stop < 0) return
            next = stop + close.length
            action(at, next)
        }
        at = text.indexOf(open, next)
    }
}

/** [text] with stretches replaced, which are given in order. */
internal class TextEdits(private val text: String) {
    private val out = StringBuilder(text.length)

    /** The end of the last stretch replaced: the next one starts here or later. */
    var end = 0
        private set

    fun replace(from: Int, to: Int, by: String = "") {
        out.append(text, end, from).append(by)
        end = to
    }

    fun result(): String = if (end == 0) text else out.append(text, end, text.length).toString()
}
