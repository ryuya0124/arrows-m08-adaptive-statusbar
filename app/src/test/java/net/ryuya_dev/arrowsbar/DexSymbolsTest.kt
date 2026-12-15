package net.ryuya_dev.arrowsbar

import net.ryuya_dev.arrowsbar.dex.ArrowsBarDexResolvers.Bindings
import net.ryuya_dev.arrowsbar.dex.DexSymbols
import net.ryuya_dev.arrowsbar.dex.compatibleDeclaredField
import net.ryuya_dev.arrowsbar.dex.compatibleDeclaredMethod
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DexSymbolsTest {
    class Renamed {
        @JvmField var baseline = 1
        fun single(input: Int) = input
        fun triple(first: String, second: String, input: Int) = first.length + second.length + input
    }

    @Test fun membersUseActualOwnerAndFullSignature() {
        val owner = Renamed::class.java
        val name = owner.name
        DexSymbols.install(listOf(mapOf(
            "class:original.Icon" to name,
            "$name#mDecorColor" to "baseline",
            "$name#getIcon(int)" to "single",
            "$name#getIcon(java.lang.String,java.lang.String,int)" to "triple",
        )))
        try {
            assertEquals(owner, DexSymbols.findClass("original.Icon", false, owner.classLoader))
            assertEquals("baseline", owner.compatibleDeclaredField("mDecorColor").name)
            assertEquals("single", owner.compatibleDeclaredMethod("getIcon", Integer.TYPE).name)
            assertEquals("triple", owner.compatibleDeclaredMethod("getIcon",
                String::class.java, String::class.java, Integer.TYPE).name)
        } finally {
            DexSymbols.install(emptyList())
        }
    }

    @Test fun jvmNamesAndResolvedTypesMatchReflection() {
        val loader = javaClass.classLoader
        val types = listOf(
            Boolean::class.java, Byte::class.java, Short::class.java, Char::class.java,
            Int::class.java, Long::class.java, Float::class.java, Double::class.java,
            Void.TYPE, String::class.java, Renamed::class.java,
        )
        for (type in types) {
            assertEquals(type.name, DexSymbols.jvmTypeName(type.name))
            assertSame(type, DexSymbols.resolveType(type.name, loader))
            if (type == Void.TYPE) continue
            for (depth in 1..2) {
                val expected = java.lang.reflect.Array.newInstance(type, *IntArray(depth)).javaClass
                val name = type.name + "[]".repeat(depth)
                assertEquals(expected.name, DexSymbols.jvmTypeName(name))
                assertSame(expected, DexSymbols.resolveType(name, loader))
            }
        }
        assertEquals("[[Ljava.lang.String;", DexSymbols.jvmTypeName("String[][]"))
        assertSame(IntArray::class.java, DexSymbols.resolveType("[I", null))
    }

    @Test fun iconParametersDistinguishEmptyAndInvalidSignatures() {
        fun parameters(signature: String): Array<Class<*>>? {
            DexSymbols.install(listOf(mapOf("icon_parameters" to signature)))
            return DexSymbols.iconParameters(javaClass.classLoader)
        }
        try {
            assertArrayEquals(
                arrayOf(Int::class.java, Boolean::class.java, IntArray::class.java,
                    Array<IntArray>::class.java, Array<Array<String>>::class.java),
                parameters("int,boolean,int[],int[][],java.lang.String[][]"),
            )
            assertArrayEquals(emptyArray<Class<*>>(), parameters(""))
            for (invalid in listOf("int,missing.Type", "void", "void[]", "boolean,", "int[")) {
                assertNull(invalid, parameters(invalid))
            }
        } finally {
            DexSymbols.install(emptyList())
        }
        assertNull(DexSymbols.iconParameters(null))
    }

    @Test fun emptyFailedScanRethrowsInsteadOfCachingMissing() {
        val bindings = Bindings()
        bindings.optional { }
        assertTrue(bindings.result().isEmpty())
        val failure = IllegalStateException("scan failed")
        bindings.optional { error("first failure") }
        bindings.optional { throw failure }
        assertSame(failure, assertThrows(IllegalStateException::class.java) { bindings.result() })
        bindings["clock_class"] = "Clock"
        assertEquals(mapOf("clock_class" to "Clock"), bindings.result())
    }
}
