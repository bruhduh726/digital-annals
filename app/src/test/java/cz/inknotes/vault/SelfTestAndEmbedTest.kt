package cz.inknotes.vault

import cz.inknotes.markdown.EmbedFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SelfTestAndEmbedTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun selfTestPassesAndCleansUp() {
        val root = tmp.newFolder("vault")
        val steps = VaultSelfTest.run(FileVaultFs(root))
        assertTrue(steps.joinToString { "${it.name}=${it.ok}:${it.error}" }, steps.all { it.ok })
        assertEquals(5, steps.size)
        assertEquals(0, root.list()!!.size)
    }

    @Test
    fun embedEncodesSpacesAndParentheses() {
        assertEquals("![](attachments/ink/ink-20261014-130501.svg)", EmbedFormatter.markdownImage("attachments/ink/ink-20261014-130501.svg"))
        assertEquals(
            "![](attachments/ink/my%20graph%20%28conflict%2020261014%29.svg)",
            EmbedFormatter.markdownImage("attachments/ink/my graph (conflict 20261014).svg"),
        )
        assertEquals("a/b.svg", EmbedFormatter.encodePath("a\\b.svg"))
    }
}
