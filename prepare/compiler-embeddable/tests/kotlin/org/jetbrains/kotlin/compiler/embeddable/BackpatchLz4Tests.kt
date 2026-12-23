package org.jetbrains.kotlin.compiler.embeddable

import com.sun.management.ThreadMXBean
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.lang.management.ManagementFactory
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader
import java.util.concurrent.TimeUnit
import java.util.zip.Checksum
import javax.tools.ToolProvider

/**
 * Upstream's regression tests of the shaded lz4-java, run on the compiler jar. ProGuard strips the XXHash implementations from
 * that jar, so the streams only work with a hash the caller brings, which these tests do.
 */
class BackpatchLz4Tests {
    private val lz4 = "org.jetbrains.kotlin.net.jpountz.lz4"

    private val compilerJars = System.getProperty("compilerClasspath").split(File.pathSeparator).map(::File)

    private fun <T> withCompilerClassLoader(vararg extra: File, block: (ClassLoader) -> T): T =
        URLClassLoader((compilerJars + extra).map { it.toURI().toURL() }.toTypedArray(), null).use(block)

    private fun ClassLoader.factory(name: String): Any = loadClass("$lz4.LZ4Factory").getMethod(name).invoke(null)

    private fun Any.call(name: String): Any = javaClass.getMethod(name).invoke(this)

    // LZ4FactoryTest and OutOfBoundsTest at v1.8.1: the unsafe decompressor reads past the input, so no factory may hand it out
    @Test
    fun testCve202512183FastestJavaInstanceDecompressesSafely() = withCompilerClassLoader { cl ->
        assertEquals("$lz4.LZ4JavaSafeFastDecompressor", cl.factory("fastestJavaInstance").call("fastDecompressor").javaClass.name)
        assertEquals("$lz4.LZ4JavaSafeFastDecompressor", cl.factory("unsafeInstance").call("fastDecompressor").javaClass.name)
    }

    // OutOfBoundsTest.copyBeyondOutput
    @Test
    fun testCve202566566SafeDecompressorLeavesNoPriorOutput() = withCompilerClassLoader { cl ->
        val decompressor = cl.factory("safeInstance").call("safeDecompressor")
        val decompress = cl.loadClass("$lz4.LZ4SafeDecompressor").getMethod("decompress", ByteArray::class.java, ByteArray::class.java)
        for (offset in 0 until 14) {
            for (length in offset until 14) {
                val compressed = ByteArray(33)
                compressed[0] = 0xe0.toByte()
                compressed[17] = length.toByte()
                compressed[18] = offset.toByte()
                compressed[20] = 0xc0.toByte()
                val output = ByteArray(14 + 4 + length + 4 + 12) { 0x77 }
                try {
                    decompress.invoke(decompressor, compressed, output)
                } catch (e: InvocationTargetException) {
                    assertEquals("$lz4.LZ4Exception", e.targetException.javaClass.name)
                    continue
                }
                assertArrayEquals(ByteArray(output.size), output, "offset $offset, length $length")
            }
        }
    }

    // OutOfBoundsTest.impossibleDeclaredLength, through the constructor every version has
    @Test
    fun testCve2026106453DeclaredLengthIsCheckedBeforeAllocating() = withCompilerClassLoader { cl ->
        val decompressorClass = cl.loadClass("$lz4.LZ4DecompressorWithLength")
        val decompressor = decompressorClass.getConstructor(cl.loadClass("$lz4.LZ4FastDecompressor"))
            .newInstance(cl.factory("safeInstance").call("fastDecompressor"))
        val decompress = decompressorClass.getMethod("decompress", ByteArray::class.java)
        val declared = 64 shl 20
        val threads = ManagementFactory.getThreadMXBean() as ThreadMXBean
        val before = threads.getThreadAllocatedBytes(Thread.currentThread().id)
        val e = assertThrows(InvocationTargetException::class.java) { decompress.invoke(decompressor, littleEndian(declared) + 0) }
        val allocated = threads.getThreadAllocatedBytes(Thread.currentThread().id) - before
        assertEquals("$lz4.LZ4Exception", e.targetException.javaClass.name)
        assertTrue(allocated < declared, "Five bytes of input allocated $allocated bytes")
    }

    private class FixedChecksum(private val hash: Long) : Checksum {
        override fun update(b: Int) {}
        override fun update(b: ByteArray, off: Int, len: Int) {}
        override fun getValue(): Long = hash
        override fun reset() {}
    }

    private fun ClassLoader.blockStream(bytes: ByteArray, checksum: Checksum, stopOnEmptyBlock: Boolean): InputStream =
        loadClass("$lz4.LZ4BlockInputStream").getConstructor(
            InputStream::class.java, loadClass("$lz4.LZ4FastDecompressor"), Checksum::class.java, Boolean::class.javaPrimitiveType
        ).newInstance(
            ByteArrayInputStream(bytes), factory("safeInstance").call("fastDecompressor"), checksum, stopOnEmptyBlock
        ) as InputStream

    private fun blockHeader(method: Int, compressedLength: Int, length: Int, hash: Int): ByteArray =
        "LZ4Block".toByteArray() + method.toByte() + littleEndian(compressedLength) + littleEndian(length) + littleEndian(hash)

    private fun littleEndian(value: Int): ByteArray = ByteArray(4) { (value ushr (8 * it)).toByte() }

    // LZ4BlockStreamingTest.testRejectsInvalidLz4CompressedLength
    @Test
    fun testCve2026106452CompressedLengthIsLimitedByTheOriginalLength() = withCompilerClassLoader { cl ->
        val block = blockHeader(0x20, 16, 16, 0) + byteArrayOf(64, 1, 2, 3, 4, 4, 0, -128, 5, 6, 7, 8, 9, 10, 11, 12)
        val end = blockHeader(0x10, 0, 0, 0)
        val e = assertThrows(IOException::class.java) { cl.blockStream(block + end, FixedChecksum(0), true).read() }
        assertEquals("Stream is corrupted", e.message)
    }

    // LZ4BlockStreamingTest.testManyEmptyBlocksRead
    @Test
    fun testCve2026106449ManyEmptyBlocks() = withCompilerClassLoader { cl ->
        val empty = blockHeader(0x10, 0, 0, 0)
        val count = 1_000_000
        val bytes = ByteArray(count * empty.size)
        for (i in 0 until count) empty.copyInto(bytes, i * empty.size)
        assertEquals(-1, cl.blockStream(bytes, FixedChecksum(0), false).read())
    }

    // LZ4FrameIOStreamTest.testBlockBuffersReusedAcrossFrames, with frames that hold no block
    @Test
    fun testCve2026106450BlockBuffersAreReusedAcrossFrames(@TempDir dir: File) {
        val source = dir.resolve("ZeroHash.java")
        source.writeText(
            """
            public class ZeroHash extends org.jetbrains.kotlin.net.jpountz.xxhash.XXHash32 {
                public int hash(byte[] buf, int off, int len, int seed) { return 0; }
                public int hash(java.nio.ByteBuffer buf, int off, int len, int seed) { return 0; }
            }
            """.trimIndent()
        )
        val classpath = compilerJars.joinToString(File.pathSeparator)
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-cp", classpath, "-d", dir.path, source.path))
        withCompilerClassLoader(dir) { cl ->
            val hashClass = cl.loadClass("org.jetbrains.kotlin.net.jpountz.xxhash.XXHash32")
            val newStream = cl.loadClass("$lz4.LZ4FrameInputStream")
                .getConstructor(InputStream::class.java, cl.loadClass("$lz4.LZ4SafeDecompressor"), hashClass)
            val decompressor = cl.factory("safeInstance").call("safeDecompressor")
            val hash = cl.loadClass("ZeroHash").getConstructor().newInstance()
            // Magic, version 01 with independent blocks, 4 MiB blocks, header hash, end mark
            val frame = littleEndian(0x184D2204) + byteArrayOf(0x60, 0x70, 0) + littleEndian(0)
            val count = 200
            val bytes = ByteArray(count * frame.size)
            for (i in 0 until count) frame.copyInto(bytes, i * frame.size)

            val threads = ManagementFactory.getThreadMXBean() as ThreadMXBean
            val before = threads.getThreadAllocatedBytes(Thread.currentThread().id)
            assertEquals(-1, (newStream.newInstance(ByteArrayInputStream(bytes), decompressor, hash) as InputStream).read())
            val allocated = threads.getThreadAllocatedBytes(Thread.currentThread().id) - before
            // One raw and one compressed buffer of 4 MiB each, plus some slack
            assertTrue(allocated < 3 * (8L shl 20), "Reading $count empty frames allocated $allocated bytes")
        }
    }

    // NativeTest.cleanupOldTempLibs, through load(): the library has no lock file any more that another user could follow
    @Test
    fun testCve2026106451NativeLibraryIsExtractedWithoutALockFile() {
        val old = System.currentTimeMillis() - TimeUnit.HOURS.toMillis(2)
        val freshLibrary = File.createTempFile("liblz4-java-", ".so")
        val oldLock = File.createTempFile("liblz4-java-", ".so.lck")
        try {
            assertTrue(oldLock.setLastModified(old))
            withCompilerClassLoader { cl ->
                try {
                    cl.loadClass("org.jetbrains.kotlin.net.jpountz.util.Native").getMethod("load").invoke(null)
                } catch (e: InvocationTargetException) {
                    // The jar has no library for macOS
                    assertTrue(e.targetException is UnsupportedOperationException, e.targetException.toString())
                }
            }
            assertTrue(freshLibrary.exists(), "The library another process is loading was deleted")
            assertFalse(oldLock.exists(), "A stale lock file was left behind")
        } finally {
            freshLibrary.delete()
            oldLock.delete()
        }
    }
}
