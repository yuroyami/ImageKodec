package io.github.yuroyami.imagekodec

import org.junit.Assume.assumeTrue
import java.io.File

/**
 * Locates the reference codec binaries the oracle suites compare against.
 *
 * These tests are only worth having if they actually run, and a hardcoded
 * `/opt/homebrew/bin` finds them on one developer's Mac and silently skips
 * everywhere else, CI included. A test that skips looks exactly like a test that
 * passes, which is the worst possible failure mode for a suite whose whole job
 * is to catch divergence from the reference.
 *
 * So: search `PATH` first, then the handful of standard prefixes across macOS
 * (Homebrew on both architectures), Linux and MacPorts.
 *
 * Searching harder does not stop a suite from skipping when the tool really is
 * absent, and CI must not stay green when that happens. So when the environment
 * variable [REQUIRE_ENV] is `1`, which only the workflow sets, [present] fails the
 * test instead of letting `assumeTrue` skip it. Locally the variable is unset, and
 * a contributor without OpenJPEG installed can still run the rest.
 *
 * Every lookup here ends in [present], and so should every check a test makes itself:
 * a skip that reads no variable stayed silent in CI for a month (#323).
 */
public object Tools {

    private val EXTRA_PREFIXES = listOf(
        "/opt/homebrew/bin",     // Homebrew, Apple silicon
        "/usr/local/bin",        // Homebrew on Intel, and the usual Linux local install
        "/usr/bin",
        "/bin",
        "/opt/local/bin",        // MacPorts
    )

    /** Set to `1` to turn a missing oracle tool from a skip into a failure. */
    const val REQUIRE_ENV = "IMAGEKODEC_REQUIRE_ORACLES"

    private val required: Boolean get() = System.getenv(REQUIRE_ENV) == "1"

    /**
     * The executable named [name], or null when it isn't installed.
     *
     * ImageMagick 7 installs `magick`, and ImageMagick 6, the version Debian and
     * Ubuntu still ship, installs the same command line as `convert`. Without the
     * fallback every suite that asks for `magick` skipped on Ubuntu, CI included.
     * Debian and Ubuntu install libde265's `dec265` as `libde265-dec265`.
     */
    fun find(name: String): File? {
        if (name == "magick") return findExact("magick") ?: findExact("convert")
        if (name == "dec265") return findExact("dec265") ?: findExact("libde265-dec265")
        return findExact(name)
    }

    private fun findExact(name: String): File? {
        val fromPath = System.getenv("PATH")
            ?.split(File.pathSeparator)
            ?.asSequence()
            ?.filter { it.isNotBlank() }
            ?.map { File(it, name) }
            ?.firstOrNull { it.canExecute() }
        if (fromPath != null) return fromPath

        return EXTRA_PREFIXES.asSequence()
            .map { File(it, name) }
            .firstOrNull { it.canExecute() }
    }

    /**
     * [found], the answer to whether something a reference test needs is here. When
     * [REQUIRE_ENV] is `1` and it is not, the calling test fails with [missing], which
     * says what is not there.
     */
    fun present(found: Boolean, missing: String): Boolean {
        if (!found && required) error("$missing, and $REQUIRE_ENV=1 forbids skipping")
        return found
    }

    /** Skips the calling test with [missing] when [found] is false, or fails it when [REQUIRE_ENV] is `1`. */
    fun assume(found: Boolean, missing: String) = assumeTrue(missing, present(found, missing))

    /** True when every one of [names] is installed, as [present] has it. */
    fun hasAll(vararg names: String): Boolean {
        val missing = names.filter { find(it) == null }
        return present(missing.isEmpty(), "oracle tool(s) ${missing.joinToString()} not found")
    }

    /** True when ffmpeg is installed with every one of [codecs], such as `libdav1d`, as [present] has it. */
    fun ffmpegHas(vararg codecs: String): Boolean {
        if (!hasAll("ffmpeg")) return false
        val ffmpeg = require("ffmpeg").path
        val listed = listOf("-encoders", "-decoders").joinToString("\n") { output(ffmpeg, "-hide_banner", it).second }
        val missing = codecs.filter { it !in listed }
        return present(missing.isEmpty(), "ffmpeg lacks ${missing.joinToString()}")
    }

    /** True when python3 is installed and imports every one of [modules], as [present] has it. */
    fun pythonHas(vararg modules: String): Boolean {
        if (!hasAll("python3")) return false
        val (code, log) = output(require("python3").path, "-c", "import ${modules.joinToString()}")
        return present(code == 0, "python3 cannot import ${modules.joinToString()}: ${log.trim().lines().last()}")
    }

    /**
     * The profile [name] of icc-profiles-free, or null when it is not installed, as [present]
     * has it. Version 2.4 of the package, in Ubuntu 26.04, has no `Gray.icc` (#110).
     */
    fun profile(name: String): File? {
        val file = File("/usr/share/color/icc", name)
        return file.takeIf { present(it.isFile, "$file (icc-profiles-free) is missing") }
    }

    /** The folder [path] of the files `tools/heic_data.py` fetches. Without it the calling test skips, as [assume] has it. */
    fun heicData(path: String): File {
        val folder = File(System.getenv("IMAGEKODEC_HEIC_DATA") ?: "../reference/heic", path)
        assume(folder.isDirectory, "no HEIC data at $folder; run tools/heic_data.py")
        return folder
    }

    /**
     * The file [name] of this repository's `tools/`. It is no dependency that may be missing: a
     * test that cannot find it was not updated with the file, so this always fails.
     */
    fun source(name: String): File =
        listOf(File("../tools", name), File("tools", name)).firstOrNull { it.isFile } ?: error("tools/$name is not in this repository")

    /**
     * The program built from the C file [name] of `tools/` with [libraries], such as `-llcms2`,
     * or null when there is no C compiler or it does not build, as [present] has it.
     */
    fun build(name: String, vararg libraries: String): File? {
        val source = source(name)
        if (!hasAll("cc")) return null
        val program = File.createTempFile(source.nameWithoutExtension, ".bin").apply { deleteOnExit() }
        val (code, log) = output(require("cc").path, "-O2", "-o", program.path, source.path, *libraries)
        return program.takeIf { present(code == 0, "could not build tools/$name with ${libraries.joinToString(" ")}: $log") }
    }

    /**
     * A new folder for the files of one test, deleted when the JVM ends. A folder of a fixed name is
     * shared by two test runs on one machine, and each deletes the files that the other still reads.
     */
    fun tempDir(name: String): File = kotlin.io.path.createTempDirectory(name).toFile().also { dir ->
        Runtime.getRuntime().addShutdownHook(Thread { dir.deleteRecursively() })
    }

    private fun output(vararg command: String): Pair<Int, String> {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        process.outputStream.close()
        val text = process.inputStream.readBytes().decodeToString()
        return process.waitFor() to text
    }

    /**
     * [find], but fails loudly instead of returning null. Use it *after*
     * [hasAll] has already gated the test, so a missing tool at that point is a
     * bug in the gate rather than an uninstalled dependency.
     */
    fun require(name: String): File =
        find(name) ?: error("$name should have been found; the availability check and this call disagree")
}
