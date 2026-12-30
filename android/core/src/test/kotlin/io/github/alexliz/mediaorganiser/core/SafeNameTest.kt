package io.github.alexliz.mediaorganiser.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeNameTest {
    private fun check(expected: String, original: String) = assertEquals(expected, SafeName.of(original))

    @Test
    fun `AC-5 every rule`() {
        check("IMG 1.jpg", "IMG 1.jpg")
        check("a_________b.jpg", "a\"*/:<>?\\|b.jpg")
        check("a___b.jpg", "a\u0000\n\u007Fb.jpg")
        check("photo.jpg", "photo.jpg. . ")
        check("_CON", "CON")
        check("_con.jpg", "con.jpg")
        check("_Lpt9.tar.gz", "Lpt9.tar.gz")
        check("_NUL .jpg", "NUL .jpg")
        check("COM0.jpg", "COM0.jpg")
        check("CONSOLE.jpg", "CONSOLE.jpg")
        check("_.hidden", ".hidden")
        check("file", "")
        check("file", " .. ")
        check("日本 é.heic", "日本 é.heic")
        check("a_b.jpg", "a\uD83Db.jpg")
    }

    @Test
    fun `AC-5 shortening keeps the extension and whole characters`() {
        val cut = SafeName.of("😀".repeat(100) + ".jpeg")
        assertEquals("😀".repeat(48) + ".jpeg", cut)
        assertEquals(200, SafeName.of("x".repeat(300)).length)
        assertTrue(SafeName.of("a." + "é".repeat(300)).toByteArray().size <= 200)
        check("x".repeat(196) + ".jpg", "x".repeat(196) + ".jpg")
    }

    @Test
    fun suffixes() {
        assertEquals("a.jpg", SafeName.withSuffix("a.jpg", 0))
        assertEquals("a_1.jpg", SafeName.withSuffix("a.jpg", 1))
        assertEquals("a.b_12.jpg", SafeName.withSuffix("a.b.jpg", 12))
        assertEquals("noext_2", SafeName.withSuffix("noext", 2))
    }
}
