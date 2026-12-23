package org.jetbrains.kotlin.compiler.embeddable

import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.ObjectInputStream
import java.io.ObjectStreamClass
import java.io.ObjectStreamConstants
import java.net.URLClassLoader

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
            val createMethod = setClass.getDeclaredMethod("create").apply { isAccessible = true }
            val sample = createMethod.invoke(null)
            val desc = ObjectStreamClass.lookup(sample.javaClass)

            val baos = ByteArrayOutputStream()
            val dos = DataOutputStream(baos)
            dos.writeShort(ObjectStreamConstants.STREAM_MAGIC.toInt())
            dos.writeShort(ObjectStreamConstants.STREAM_VERSION.toInt())
            dos.writeByte(ObjectStreamConstants.TC_OBJECT.toInt())
            dos.writeByte(ObjectStreamConstants.TC_CLASSDESC.toInt())
            dos.writeUTF(setClass.name)
            dos.writeLong(desc.serialVersionUID)
            dos.writeByte((ObjectStreamConstants.SC_SERIALIZABLE.toInt() or ObjectStreamConstants.SC_WRITE_METHOD.toInt()))
            dos.writeShort(0)
            dos.writeByte(ObjectStreamConstants.TC_ENDBLOCKDATA.toInt())
            dos.writeByte(ObjectStreamConstants.TC_NULL.toInt())
            dos.writeByte(ObjectStreamConstants.TC_BLOCKDATA.toInt())
            dos.writeByte(4)
            dos.writeInt(100_000_000)
            dos.writeByte(ObjectStreamConstants.TC_ENDBLOCKDATA.toInt())
            dos.flush()

            val ois = object : ObjectInputStream(ByteArrayInputStream(baos.toByteArray())) {
                override fun resolveClass(desc: ObjectStreamClass): Class<*> =
                    cl.loadClass(desc.name)
            }
            assertThrows(Exception::class.java) {
                ois.readObject()
            }
        }
    }
}
