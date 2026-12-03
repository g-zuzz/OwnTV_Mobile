package tv.own.owntv.mobile.ui.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.mobile.ui.screens.library.RECORDING_ITEM_ID
import tv.own.owntv.mobile.ui.screens.library.VodPlayback

class VodFavoriteTargetTest {

    @Test
    fun `a film is its own favourite`() {
        val film = VodPlayback(MediaType.MOVIE, 7L, "Film", sourceId = 1L)
        assertEquals(MediaType.MOVIE to 7L, vodFavoriteTarget(film))
    }

    @Test
    fun `an episode is favourited by its show`() {
        val episode = VodPlayback(MediaType.EPISODE, 70L, "Show", "S1 E2", seriesId = 9L, sourceId = 1L)
        assertEquals(MediaType.SERIES to 9L, vodFavoriteTarget(episode))
    }

    @Test
    fun `an episode that does not carry its show has nothing to favourite`() {
        assertNull(vodFavoriteTarget(VodPlayback(MediaType.EPISODE, 70L, "Show")))
    }

    @Test
    fun `a recording has nothing to favourite`() {
        assertNull(vodFavoriteTarget(VodPlayback(MediaType.LIVE, RECORDING_ITEM_ID, "Recording", categoryId = 3L)))
    }

    @Test
    fun `nothing playing has nothing to favourite`() {
        assertNull(vodFavoriteTarget(null))
    }
}
