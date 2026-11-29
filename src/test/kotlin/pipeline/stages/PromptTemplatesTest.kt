package pipeline.stages

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PromptTemplatesTest {

    @Test
    fun `renderStrict substitutes known placeholders`() {
        assertEquals("x", PromptTemplates.renderStrict("{{a}}", mapOf("a" to "x")))
    }

    @Test
    fun `renderStrict rejects an unknown placeholder and names it`() {
        val error = assertFailsWith<IllegalArgumentException> {
            PromptTemplates.renderStrict("before {{missing}} after", mapOf("a" to "x"))
        }
        assertTrue(error.message!!.contains("{{missing}}"), "message was: ${error.message}")
    }

    @Test
    fun `renderStrict rejects a placeholder introduced by a value`() {
        val error = assertFailsWith<IllegalArgumentException> {
            PromptTemplates.renderStrict("value: {{a}}", mapOf("a" to "{{nested}}"))
        }
        assertTrue(error.message!!.contains("{{nested}}"), "message was: ${error.message}")
    }

    @Test
    fun `render stays lenient about unresolved placeholders`() {
        assertEquals("value: {{nested}}", PromptTemplates.render("value: {{a}}", mapOf("a" to "{{nested}}")))
        assertEquals("before {{missing}} after", PromptTemplates.render("before {{missing}} after", emptyMap()))
    }
}
