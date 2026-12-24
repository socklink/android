package sols.sync.agent

import org.junit.Assert.assertEquals
import org.junit.Test
import sols.sync.agent.core.Reflexes
import sols.sync.agent.core.Tool
import sols.sync.agent.speech.NanoSpeechInput
import java.util.Locale

class NanoSpeechTest {
    @Test
    fun theFullStopOfASentenceIsNotTyped() {
        assertEquals("Type hello", NanoSpeechInput.spoken("Type hello. "))
        assertEquals("Is it done?", NanoSpeechInput.spoken("Is it done?"))
        assertEquals("Wait...", NanoSpeechInput.spoken("Wait..."))
        assertEquals("", NanoSpeechInput.spoken("."))
        val call = Reflexes.plan(NanoSpeechInput.spoken("Type hello.")).single().calls!!.single()
        assertEquals(Tool.TYPE_TEXT, call.tool)
        assertEquals("hello", call.args["text"])
    }

    @Test
    fun otherKindsOfEnglishFallBackToAmerican() {
        val india = Locale.forLanguageTag("en-IN")
        assertEquals(listOf(india, Locale.US), NanoSpeechInput.languages(india))
        assertEquals(listOf(Locale.US), NanoSpeechInput.languages(Locale.US))
        assertEquals(listOf(Locale.GERMANY), NanoSpeechInput.languages(Locale.GERMANY))
    }
}
