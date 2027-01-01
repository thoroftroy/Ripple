package dev.wonderdesk.ripple

import org.junit.Assert.assertEquals
import org.junit.Test

class LastSaidTest {
    private val rule = "─".repeat(60)
    @Test fun leavesOutTheBoxAndTheStatus() = assertEquals(listOf("I fixed the parser.", "", "All 12 tests pass."),
        lastSaid("● I fixed the parser.\n\n  All 12 tests pass.\n\n$rule\n❯ half a thought\n$rule\n  ⏵⏵ auto mode on (shift+tab to cycle)\n\n"))
    @Test fun aQuestionIsShownWhole() = assertEquals(listOf("Do you want to run this?", "❯ 1. Yes", "2. No"), lastSaid("$rule\n Do you want to run this?\n ❯ 1. Yes\n   2. No\n"))
    @Test fun readsOpenCode() = assertEquals(listOf("All done, the error is gone.", "", "Anything else?"),
        lastSaid(" • Title +\n  ┃\n  ┃  hello\n  ┃\n\n     All done, the error is gone.\n\n     Anything else?\n\n     Build · Big Model · 7.1s\n\n  ┃\n  ┃\n  ┃  Build · Big Model\n  ╹▀▀▀▀▀▀\n  ~/p    ctrl+p commands\n"))
    @Test fun openCodeAskingIsShownWhole() = assertEquals("△ Permission required", lastSaid("  ┃\n  ┃  △ Permission required\n  ┃\n  ┃  $ touch hello\n").first())
    @Test fun anEmptyScreenSaysNothing() = assertEquals(emptyList<String>(), lastSaid("\n\n  \n"))
}
