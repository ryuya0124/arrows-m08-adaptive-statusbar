package net.ryuya_dev.arrowsbar

import net.ryuya_dev.arrowsbar.dex.DexSymbols
import net.ryuya_dev.arrowsbar.dex.compatibleDeclaredField
import net.ryuya_dev.arrowsbar.dex.compatibleDeclaredMethod
import org.junit.Assert.assertEquals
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
}
