package ai.frigate.android

import ai.frigate.nvr.plainEnglish
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class CoreLinkTest {
    @Test
    fun appCanSeeTheRulesFormatter() {
        val text = plainEnglish("Person", "back door", 1_764_633_720_000, ZoneOffset.UTC)
        assertTrue(text.startsWith("person at back door at "))
    }
}
