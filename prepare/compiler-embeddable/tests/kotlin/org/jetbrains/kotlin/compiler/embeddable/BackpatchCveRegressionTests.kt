package org.jetbrains.kotlin.compiler.embeddable

import com.sun.management.ThreadMXBean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.io.ObjectStreamClass
import java.lang.management.ManagementFactory
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader
import java.util.concurrent.atomic.AtomicInteger

class BackpatchCveRegressionTests {

    private fun withCompilerClassLoader(block: (URLClassLoader) -> Unit) {
        val cp = System.getProperty("compilerClasspath")
            ?: error("compilerClasspath system property not set")
        val urls = cp.split(File.pathSeparator).map { File(it).toURI().toURL() }.toTypedArray()
        URLClassLoader(urls, null).use(block)
    }

    private class Colliding(val id: Int, val comparisons: AtomicInteger) : Comparable<Colliding> {
        override fun hashCode(): Int = 42
        override fun equals(other: Any?): Boolean {
            comparisons.incrementAndGet()
            return other is Colliding && id == other.id
        }

        override fun compareTo(other: Colliding): Int {
            comparisons.incrementAndGet()
            return id.compareTo(other.id)
        }
    }

    @Test
    fun testCve2026118042GuavaLinkedHashMultimapHashFloodingProtection() {
        withCompilerClassLoader { cl ->
            val multimapClass = cl.loadClass("org.jetbrains.kotlin.com.google.common.collect.LinkedHashMultimap")
            val multimap = multimapClass.getMethod("create").invoke(null)
            val put = multimapClass.getMethod("put", Any::class.java, Any::class.java).apply { isAccessible = true }
            val size = multimapClass.getMethod("size").apply { isAccessible = true }

            val comparisons = AtomicInteger()
            val count = 2000
            for (i in 0 until count) {
                put.invoke(multimap, "k", Colliding(i, comparisons))
            }
            assertEquals(count, size.invoke(multimap))
            // Comparing each value with all earlier ones takes about two million comparisons
            assertTrue(comparisons.get() < 200_000, "Adding $count colliding values took $comparisons comparisons")
        }
    }

    @Test
    fun testCve2026102554GuavaCompactHashSetDeserializationBound() {
        withCompilerClassLoader { cl ->
            val setClass = cl.loadClass("org.jetbrains.kotlin.com.google.common.collect.CompactHashSet")
            val set = setClass.getDeclaredMethod("create").apply { isAccessible = true }.invoke(null)
            @Suppress("UNCHECKED_CAST")
            (set as MutableSet<Any>).add(1)
            val serialized = ByteArrayOutputStream()
            ObjectOutputStream(serialized).use { it.writeObject(set) }

            // As in Guava's CompactHashSetTest.testDeserializeWithHugeSize, the stream claims far more than its one element
            val claimsHugeSize = object : ObjectInputStream(ByteArrayInputStream(serialized.toByteArray())) {
                override fun resolveClass(desc: ObjectStreamClass): Class<*> = Class.forName(desc.name, false, cl)

                override fun readInt(): Int {
                    super.readInt()
                    return 4_000_000
                }
            }
            // Guava's test waits for an OutOfMemoryError, which ends this test process or, with a large heap, never comes
            val threads = ManagementFactory.getThreadMXBean() as ThreadMXBean
            val before = threads.getThreadAllocatedBytes(Thread.currentThread().id)
            assertThrows(IOException::class.java) { claimsHugeSize.readObject() }
            val allocated = threads.getThreadAllocatedBytes(Thread.currentThread().id) - before
            assertTrue(allocated < 16 * 1024 * 1024, "Reading a set of one element allocated $allocated bytes")
        }
    }

    @Test
    fun testCve202122569ProtobufUnknownFieldSetIsNotShipped() {
        assertNoClassNamed("org.jetbrains.kotlin.protobuf.UnknownFieldSet")
    }

    private fun assertNoClassNamed(name: String) = withCompilerClassLoader { cl ->
        // The lite runtime, which the compiler parses metadata with, has to be there for the absence to mean anything
        cl.loadClass("org.jetbrains.kotlin.protobuf.GeneratedMessageLite")
        assertThrows(ClassNotFoundException::class.java) { cl.loadClass(name) }
    }

    @Test
    fun testCve2026106453Lz4DecompressorWithLengthRejectsBogusHeader() {
        withCompilerClassLoader { cl ->
            val factoryClass = cl.loadClass("org.jetbrains.kotlin.net.jpountz.lz4.LZ4Factory")
            val safeInstance = factoryClass.getMethod("safeInstance").invoke(null)
            val safeDecompressor = factoryClass.getMethod("safeDecompressor").invoke(safeInstance)

            val safeDecompIface = cl.loadClass("org.jetbrains.kotlin.net.jpountz.lz4.LZ4SafeDecompressor")
            val wrapperClass = cl.loadClass("org.jetbrains.kotlin.net.jpountz.lz4.LZ4DecompressorWithLength")
            val wrapper = wrapperClass.getConstructor(safeDecompIface).newInstance(safeDecompressor)
            val decompress = wrapperClass.getMethod("decompress", ByteArray::class.java)

            val payload = byteArrayOf(0x00, 0x00, 0x00, 0x40, 0x00)
            val ex = assertThrows(InvocationTargetException::class.java) {
                decompress.invoke(wrapper, payload)
            }
            assertEquals(
                "org.jetbrains.kotlin.net.jpountz.lz4.LZ4Exception",
                ex.targetException.javaClass.name,
                "Expected LZ4Exception instead of allocating 1 GiB, got: ${ex.targetException}"
            )
        }
    }
}
