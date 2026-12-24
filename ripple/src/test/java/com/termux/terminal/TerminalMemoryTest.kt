package com.termux.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A terminal may only hold the lines it has. Ripple 0.11.2 ran out of memory because a change of width made room for all of them at once. */
class TerminalMemoryTest {
    private val out = object : TerminalOutput() {
        override fun write(data: ByteArray?, offset: Int, count: Int) {}
        override fun titleChanged(oldTitle: String?, newTitle: String?) {}
        override fun onCopyTextToClipboard(text: String?) {}
        override fun onPasteTextFromClipboard() {}
        override fun onBell() {}
        override fun onColorsChanged() {}
    }
    private val client = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(TerminalSessionClient::class.java)) { _, _, _ -> null } as TerminalSessionClient
    private fun emulator(cols: Int, rows: Int, history: Int) = TerminalEmulator(out, cols, rows, 10, 20, history, client)
    private fun TerminalEmulator.say(lines: IntRange) { lines.forEach { val b = "line $it\r\n".toByteArray(); append(b, b.size) } }
    private fun TerminalEmulator.held() = screen.mLines.count { it != null }

    @Test fun aNewWidthKeepsOnlyTheLinesThereAre() {
        val e = emulator(60, 30, 20_000); e.say(1..100)
        for (w in listOf(200, 60, 120, 58)) { e.resize(w, 30, 10, 20); assertTrue("holds ${e.held()} rows at $w", e.held() < 200) }
        val text = e.screen.transcriptText
        for (i in 1..100) assertTrue("line $i", text.contains("line $i\n") || text.trimEnd().endsWith("line $i"))
    }

    @Test fun keepsWorkingAfterAChangeOfWidthWithAFullHistory() {
        val e = emulator(40, 10, 100); e.say(1..500); e.resize(90, 24, 10, 20); e.say(501..1500); e.resize(33, 12, 10, 20); e.say(1501..1600)
        val top = "\u001b[3;8r\u001b[8;1H\n\n\n\u001b[r".toByteArray(); e.append(top, top.size); e.say(1601..1700)
        assertTrue(e.screen.transcriptText.trimEnd().endsWith("line 1700")); assertEquals(100, e.held())
    }

    @Test fun trimmingDropsTheOldestLines() {
        val e = emulator(60, 30, 20_000); e.say(1..5000)
        e.screen.trimTranscript(200)
        assertEquals(200, e.screen.activeTranscriptRows); assertTrue("holds ${e.held()}", e.held() <= 231)
        assertTrue(e.screen.transcriptText.contains("line 4900\n")); e.say(5001..5100); assertEquals(300, e.screen.activeTranscriptRows)
        assertTrue(e.screen.transcriptText.contains("line 5100"))
    }
}
