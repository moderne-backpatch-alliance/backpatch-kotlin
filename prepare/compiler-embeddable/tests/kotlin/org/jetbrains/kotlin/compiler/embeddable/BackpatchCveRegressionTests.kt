package org.jetbrains.kotlin.compiler.embeddable

import com.sun.management.ThreadMXBean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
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
import java.util.Properties

class BackpatchCveRegressionTests {

    private fun withCompilerClassLoader(block: (URLClassLoader) -> Unit) {
        val cp = System.getProperty("compilerClasspath")
            ?: error("compilerClasspath system property not set")
        val urls = cp.split(File.pathSeparator).map { File(it).toURI().toURL() }.toTypedArray()
        URLClassLoader(urls, null).use(block)
    }

    private data class CollidingComparable(val id: Int) : Comparable<CollidingComparable> {
        override fun hashCode(): Int = 42
        override fun compareTo(other: CollidingComparable): Int = id.compareTo(other.id)
    }

    @Test
    fun testCve2026118042GuavaLinkedHashMultimapHashFloodingProtection() {
        withCompilerClassLoader { cl ->
            val multimapClass = cl.loadClass("org.jetbrains.kotlin.com.google.common.collect.LinkedHashMultimap")
            val createMethod = multimapClass.getMethod("create").apply { isAccessible = true }
            val putMethod = multimapClass.getMethod("put", Any::class.java, Any::class.java).apply { isAccessible = true }
            val getMethod = multimapClass.getMethod("get", Any::class.java).apply { isAccessible = true }

            val multimap = createMethod.invoke(null)
            // Insert enough colliding values under one key to trigger hash-flooding fallback
            for (i in 0 until 512) {
                putMethod.invoke(multimap, "k", CollidingComparable(i))
            }

            val wrappedSet = getMethod.invoke(multimap, "k")
            val backingSet = wrappedSet.javaClass.superclass.getDeclaredField("delegate").apply { isAccessible = true }.get(wrappedSet)
            val delegateOrNull = backingSet.javaClass.getDeclaredMethod("delegateOrNull").apply { isAccessible = true }
            assertNotNull(
                delegateOrNull.invoke(backingSet),
                "LinkedHashMultimap.ValueSet should convert to a hash-flooding-resistant delegate on heavy collisions"
            )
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
    fun testCve2026106453Lz4DecompressorWithLengthRejectsBogusHeader() {
        withCompilerClassLoader { cl ->
            val factoryClass = cl.loadClass("org.jetbrains.kotlin.net.jpountz.lz4.LZ4Factory")
            val safeInstance = factoryClass.getMethod("safeInstance").invoke(null)
            val safeDecompressor = factoryClass.getMethod("safeDecompressor").invoke(safeInstance)

            val safeDecompIface = cl.loadClass("org.jetbrains.kotlin.net.jpountz.lz4.LZ4SafeDecompressor")
            val wrapperClass = cl.loadClass("org.jetbrains.kotlin.net.jpountz.lz4.LZ4DecompressorWithLength")
            val wrapper = wrapperClass.getConstructor(safeDecompIface).newInstance(safeDecompressor)
            val decompress = wrapperClass.getMethod("decompress", ByteArray::class.java)

            // 5-byte payload whose 4-byte LE header claims 1 GiB decompressed output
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

    @Test
    fun testCve2026118259OpenTelemetryApiUpdated() {
        withCompilerClassLoader { cl ->
            val stream = cl.getResourceAsStream("org/jetbrains/kotlin/io/opentelemetry/api/version.properties")
            assertNotNull(stream, "Expected shaded OpenTelemetry version.properties")
            val props = Properties().apply { stream!!.use { load(it) } }
            assertEquals("1.69.1", props.getProperty("sdk.version"))
        }
    }

    @Test
    fun testCve20247254ProtobufRecursionLimitEnforced() {
        withCompilerClassLoader { cl ->
            val cisClass = cl.loadClass("org.jetbrains.kotlin.protobuf.CodedInputStream")
            val newInstance = cisClass.getMethod("newInstance", ByteArray::class.java)
            val skipMessage = cisClass.getMethod("skipMessage")

            // 200 nested start-group tags (field 1, wire type 3 => 0x0B)
            val nestedGroups = ByteArray(200) { 0x0B }
            val cis = newInstance.invoke(null, nestedGroups)
            val ex = assertThrows(InvocationTargetException::class.java) {
                skipMessage.invoke(cis)
            }
            assertEquals(
                "org.jetbrains.kotlin.protobuf.InvalidProtocolBufferException",
                ex.targetException.javaClass.name
            )
            assertTrue(
                ex.targetException.message?.contains("nesting", ignoreCase = true) == true,
                "Expected recursion/nesting limit error, got: ${ex.targetException.message}"
            )
        }
    }

    @Test
    fun testCve202122569ProtobufUnknownFieldSetIsNotShipped() {
        assertNoClassNamed("org.jetbrains.kotlin.protobuf.UnknownFieldSet")
    }

    @Test
    fun testCve20223509ProtobufTextFormatIsNotShipped() {
        assertNoClassNamed("org.jetbrains.kotlin.protobuf.MessageReflection\$BuilderAdapter")
        assertNoClassNamed("org.jetbrains.kotlin.protobuf.TextFormat")
    }

    private fun assertNoClassNamed(name: String) = withCompilerClassLoader { cl ->
        // The lite runtime, which the compiler parses metadata with, has to be there for the absence to mean anything
        cl.loadClass("org.jetbrains.kotlin.protobuf.GeneratedMessageLite")
        assertThrows(ClassNotFoundException::class.java) { cl.loadClass(name) }
    }
}
