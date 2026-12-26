package io.github.yuroyami.imagekodec.internal.flate

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.codec.ByteSource
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.createCleaner
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.cstr
import kotlinx.cinterop.free
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import platform.posix.RTLD_LAZY
import platform.posix.dlopen
import platform.posix.dlsym
import platform.zlib.ZLIB_VERSION
import platform.zlib.Z_BUF_ERROR
import platform.zlib.Z_NO_FLUSH
import platform.zlib.Z_OK
import platform.zlib.Z_STREAM_END
import platform.zlib.z_stream

internal actual fun systemInflate(input: ByteSource, trailer: Int, maximum: Long): DeflateData? =
    LibzInflater.open()?.let { SystemInflateSource(it, input) }

/**
 * `inflate` of the libz that every Apple OS ships. It is looked up at run time: a direct call would make every app that
 * takes this library in a static framework add `-lz` to its own link step.
 */
@OptIn(ExperimentalForeignApi::class)
private object Libz {
    private val library = dlopen("/usr/lib/libz.1.dylib", RTLD_LAZY)

    val init = dlsym(library, "inflateInit2_")?.reinterpret<CFunction<(CPointer<z_stream>?, Int, CPointer<ByteVar>?, Int) -> Int>>()
    val inflate = dlsym(library, "inflate")?.reinterpret<CFunction<(CPointer<z_stream>?, Int) -> Int>>()
    val end = dlsym(library, "inflateEnd")?.reinterpret<CFunction<(CPointer<z_stream>?) -> Int>>()
}

/** The state of one libz stream, freed once. */
@OptIn(ExperimentalForeignApi::class)
private class LibzStream(val stream: z_stream) {
    private var open = true

    fun free() {
        if (!open) return
        open = false
        Libz.end!!(stream.ptr)
        nativeHeap.free(stream)
    }
}

@OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)
private class LibzInflater(private val state: LibzStream) : SystemInflater {
    private var bytes = ByteArray(0)
    private var at = 0
    override var left = 0
        private set
    private var finished = false

    /** Frees the stream of a decode that stops halfway. */
    @Suppress("unused")
    private val cleaner = createCleaner(state) { it.free() }

    override fun input(bytes: ByteArray, length: Int) {
        this.bytes = bytes
        at = 0
        left = length
    }

    override fun inflate(into: ByteArray, offset: Int, length: Int): Int {
        if (finished) return -1
        if (left == 0 && bytes.isEmpty()) return 0
        val stream = state.stream
        return bytes.usePinned { from ->
            into.usePinned { to ->
                // libz may hold output back when the last call filled its room, so it is called without input too.
                stream.next_in = if (left > 0) from.addressOf(at).reinterpret() else null
                stream.avail_in = left.toUInt()
                stream.next_out = to.addressOf(offset).reinterpret()
                stream.avail_out = length.toUInt()
                val code = Libz.inflate!!(stream.ptr, Z_NO_FLUSH)
                at += left - stream.avail_in.toInt()
                left = stream.avail_in.toInt()
                val written = length - stream.avail_out.toInt()
                stream.next_in = null
                stream.next_out = null
                when {
                    code == Z_STREAM_END -> {
                        finished = true
                        if (written > 0) written else -1
                    }
                    code != Z_OK && code != Z_BUF_ERROR || written == 0 && left > 0 -> throw ArchiveFormatException("deflate: libz gives $code", 0)
                    else -> written
                }
            }
        }
    }

    override fun close() = state.free()

    companion object {
        /** A stream of raw DEFLATE data, or null when libz does not give one. */
        fun open(): LibzInflater? {
            if (Libz.init == null || Libz.inflate == null || Libz.end == null) return null
            val stream = nativeHeap.alloc<z_stream>()
            stream.zalloc = null
            stream.zfree = null
            stream.opaque = null
            stream.next_in = null
            stream.avail_in = 0u
            val code = memScoped { Libz.init!!(stream.ptr, -15, ZLIB_VERSION.cstr.ptr, sizeOf<z_stream>().toInt()) }
            if (code == Z_OK) return LibzInflater(LibzStream(stream))
            nativeHeap.free(stream)
            return null
        }
    }
}
