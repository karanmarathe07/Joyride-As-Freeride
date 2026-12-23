package inc.`fun`.joyride.draw

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DrawingValidationTest {
    @Test fun multiPartHousePlanValidatesWithDefaults() {
        val plan = JSONObject(
            """
            {
              "color": "orange",
              "stroke_width": 6,
              "elements": [
                {"shape": "rounded_rect", "points": [[300,400],[700,750]], "text": ""},
                {"shape": "freehand", "points": [[260,400],[500,230],[740,400]]},
                {"shape": "rect", "points": [[460,580],[540,750]]},
                {"shape": "label", "points": [[500,180]], "text": "My house"}
              ]
            }
            """.trimIndent(),
        )
        val parsed = DrawingValidator.parsePlan(plan)
        assertTrue(parsed.error ?: "", parsed.ok)
        val value = parsed.value!!
        assertEquals(4, value.elements.size)
        assertEquals("#FB923C", value.elements[0].color)
        assertEquals(6f, value.elements[1].strokeWidth!!, 0f)
        assertEquals("My house", value.elements[3].text)
        assertEquals(8, value.elements[0].points.size + value.elements[1].points.size + value.elements[2].points.size + value.elements[3].points.size)
    }

    @Test fun rejectsMalformedGeometryAndLimits() {
        fun err(element: String): String? =
            DrawingValidator.parseElement(JSONObject(element)).error

        assertNotNull(err("""{"shape":"circle","points":[[0,0]]}"""))
        assertNotNull(err("""{"shape":"circle","points":[[0,0],[1001,10]]}"""))
        assertNotNull(err("""{"shape":"arrow","points":[[100,100],[100,100]]}"""))
        assertNotNull(err("""{"shape":"label","points":[[100,100]]}"""))
        assertNotNull(err("""{"shape":"callout","points":[[100,100]],"text":""}"""))
        assertNotNull(err("""{"shape":"spaceship","points":[[0,0],[10,10]]}"""))
        assertNotNull(err("""{"shape":"freehand","points":[[0,0]]}"""))
        assertNotNull(err("""{"shape":"circle","points":[[0,0],[10,10]],"stroke_width":99}"""))
        assertNotNull(err("""{"shape":"circle","points":[[0,0],[10,10]],"color":"chartreuse"}"""))
        val many = (1..70).joinToString(",") { """{"shape":"line","points":[[0,0],[10,10]]}""" }
        val plan = DrawingValidator.parsePlan(JSONObject("""{"elements":[$many]}"""))
        assertNotNull(plan.error)
        assertNull(DrawingValidator.parsePlan(JSONObject("""{"elements":[]}""")).value)
    }

    @Test fun svgPathIsValidatedAndConverted() {
        val ok = DrawingValidator.parseElement(
            JSONObject("""{"shape":"path","svg_path":"M 100 100 L 300 100 Q 350 150 300 200 l 0 100 Z","color":"#3B82F6"}"""),
        )
        assertTrue(ok.error ?: "", ok.ok)
        val element = ok.value!!
        assertEquals(DrawKind.PATH, element.kind)
        assertTrue(element.commands.size >= 4)
        val bounds = DrawingValidator.boundsOf(element)
        assertNotNull(bounds)
        assertEquals(100f, bounds!!.left, 1f)
        assertEquals(300f, bounds.bottom, 1f)

        val arc = SvgPathParser.parse("M 0 0 A 10 10 0 0 1 20 20")
        assertNotNull(arc.error)
        val outside = SvgPathParser.parse("M 0 0 L 1200 10")
        assertNotNull(outside.error)
        val leftover = SvgPathParser.parse("M 0 0 X 10 10")
        assertNotNull(leftover.error)
        val relative = SvgPathParser.parse("m 100 100 l 100 0 v 100 h -100 z")
        assertTrue(relative.ok)
        val noMove = SvgPathParser.parse("L 10 10 L 20 20")
        assertNotNull(noMove.error)
    }

    @Test fun privacyRejectsPrivateLabelsAndSanitizes() {
        val email = DrawingValidator.parseElement(
            JSONObject("""{"shape":"label","points":[[50,50]],"text":"user@example.com"}"""),
        )
        assertNotNull(email.error)
        val otp = DrawingValidator.parseElement(
            JSONObject("""{"shape":"label","points":[[50,50]],"text":"OTP: 482913"}"""),
        )
        assertNotNull(otp.error)
        val card = DrawingValidator.parseElement(
            JSONObject("""{"shape":"label","points":[[50,50]],"text":"4111 1111 1111 1111"}"""),
        )
        assertNotNull(card.error)
        val safe = DrawingValidator.parseElement(
            JSONObject("""{"shape":"label","points":[[50,50]],"text":"Password settings"}"""),
        )
        assertTrue(safe.error ?: "", safe.ok)
        assertEquals("Password settings", safe.value!!.text)
        assertTrue(DrawingPrivacy.looksPrivate("a@b.com"))
        assertFalse(DrawingPrivacy.looksPrivate("Wi-Fi"))
        assertEquals("[hidden]", DrawingPrivacy.sanitizeLabel("a@b.com"))
    }

    @Test fun paletteAndSelectorParsing() {
        assertEquals("#3B82F6", DrawPalette.normalize("blue"))
        assertEquals("#22D3EE", DrawPalette.normalize(" Cyan "))
        assertEquals("#aabbcc", DrawPalette.normalize("#abc"))
        assertEquals("#123456", DrawPalette.normalize("#123456"))
        assertNull(DrawPalette.normalize("not-a-color"))

        assertEquals(DrawingSelector.LAST, DrawingValidator.parseSelector(JSONObject("{}")))
        assertEquals(DrawingSelector.ALL, DrawingValidator.parseSelector(JSONObject("""{"target":"all"}""")))
        assertEquals("d3", DrawingValidator.parseSelector(JSONObject("""{"target":"D3"}""")).id)
        assertEquals("arrow", DrawingValidator.parseSelector(JSONObject("""{"target":"arrow"}""")).kind)
        assertEquals("rounded_rect", DrawingValidator.parseSelector(JSONObject("""{"kind":"box"}""")).kind)
    }
}
