package net.openradiolink.app

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class UpwardOverscrollBlockerTest {
    private val blocker = UpwardOverscrollBlocker()

    @Test
    fun consumesRemainingUpwardScroll() {
        val result = blocker.onPostScroll(
            consumed = Offset(0f, -12f),
            available = Offset(4f, -38.5f),
            source = NestedScrollSource.UserInput,
        )
        assertEquals(Offset(0f, -38.5f), result)
    }

    @Test
    fun passesThroughDownwardScrollForDismiss() {
        val result = blocker.onPostScroll(
            consumed = Offset.Zero,
            available = Offset(0f, 42f),
            source = NestedScrollSource.UserInput,
        )
        assertEquals(Offset.Zero, result)
    }

    @Test
    fun consumesUpwardPostFlingAndPassesDownwardFling() = runTest {
        val up = blocker.onPostFling(
            consumed = Velocity(0f, -200f),
            available = Velocity(10f, -1800f),
        )
        assertEquals(Velocity(0f, -1800f), up)

        val down = blocker.onPostFling(
            consumed = Velocity.Zero,
            available = Velocity(0f, 1500f),
        )
        assertEquals(Velocity.Zero, down)
    }
}
