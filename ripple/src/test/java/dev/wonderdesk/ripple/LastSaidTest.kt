package dev.wonderdesk.ripple

import org.junit.Assert.assertEquals
import org.junit.Test

class LastSaidTest {
    private val rule = "─".repeat(60)
    @Test fun leavesOutTheBoxAndTheStatus() = assertEquals(listOf("I fixed the parser.", "", "All 12 tests pass."),
        lastSaid("● I fixed the parser.\n\n  All 12 tests pass.\n\n$rule\n❯ half a thought\n$rule\n  ⏵⏵ auto mode on (shift+tab to cycle)\n\n"))
    @Test fun aQuestionIsShownWhole() = assertEquals(listOf("Do you want to run this?", "❯ 1. Yes", "2. No"), lastSaid("$rule\n Do you want to run this?\n ❯ 1. Yes\n   2. No\n"))
    @Test fun anEmptyScreenSaysNothing() = assertEquals(emptyList<String>(), lastSaid("\n\n  \n"))
}
