package app.pocketpilot.core.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class JsonArgsTest {
    private val args = Json.parseToJsonElement("""{"s":"a","n":7,"b":true,"nul":null,"o":{},"big":9999999999}""").jsonObject

    @Test
    fun `reads each primitive type`() {
        assertEquals("a", args.string("s"))
        assertEquals("7", args.string("n"))
        assertEquals(7, args.int("n"))
        assertEquals(9_999_999_999L, args.long("big"))
        assertEquals(true, args.boolean("b"))
    }

    @Test
    fun `missing, null, object and mistyped values are null`() {
        assertNull(args.string("missing"))
        assertNull(args.string("nul"))
        assertNull(args.string("o"))
        assertNull(args.int("s"))
        assertNull(args.boolean("s"))
    }

    @Test
    fun `an integer too big for an Int is refused, not read as missing`() {
        val e = assertFailsWith<ToolException> { args.int("big") }
        assertEquals(ToolErrorCode.INVALID_ARGUMENTS, e.code)
    }
}
