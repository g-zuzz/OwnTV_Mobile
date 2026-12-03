package tv.own.owntv.mobile.ui.screens.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.Locale
import tv.own.owntv.core.player.TrackLanguages

/** The remembered language list is the one core would build, in the same order, and is worked out once. */
class TrackLanguageNamesTest {

    @Test
    fun `same codes, names and order as core`() {
        listOf(Locale.ENGLISH, Locale.GERMAN, Locale.forLanguageTag("tr")).forEach { display ->
            val expected = TrackLanguages.sortedFor(display).map { it to TrackLanguages.displayName(it, display) }
            assertEquals(display.toLanguageTag(), expected, trackLanguageNames(display))
        }
    }

    @Test
    fun `built once per display language`() {
        assertSame(trackLanguageNames(Locale.FRENCH), trackLanguageNames(Locale.FRENCH))
    }
}
