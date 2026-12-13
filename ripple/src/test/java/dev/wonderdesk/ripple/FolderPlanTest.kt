package dev.wonderdesk.ripple

import org.junit.Assert.assertEquals
import org.junit.Test

class FolderPlanTest {
    private val a = Stamp(1, 1); private val b = Stamp(2, 2); private val c = Stamp(3, 3)
    private fun plan(phone: Map<String, Stamp>, computer: Map<String, Stamp>, base: Map<String, Pairing> = emptyMap(),
                     pd: Set<String> = emptySet(), cd: Set<String> = emptySet(), bd: Set<String> = emptySet(), skip: Set<String> = emptySet()) = planFolder(phone, computer, base, pd, cd, bd, skip)

    @Test fun firstOpenBringsFilesAndEmptyFolders() = assertEquals(listOf(Step.MakeDirHere("docs"), Step.Download("x.md")), plan(emptyMap(), mapOf("x.md" to a), cd = setOf("docs")))
    @Test fun nothingToDoWhenBothAreAsBefore() = assertEquals(emptyList<Step>(), plan(mapOf("x" to a), mapOf("x" to b), mapOf("x" to Pairing(a, b))))
    @Test fun editsTravelEachWay() {
        val base = mapOf("x" to Pairing(a, b))
        assertEquals(listOf(Step.Upload("x")), plan(mapOf("x" to c), mapOf("x" to b), base))
        assertEquals(listOf(Step.Download("x")), plan(mapOf("x" to a), mapOf("x" to c), base))
        assertEquals(listOf(Step.Both("x")), plan(mapOf("x" to c), mapOf("x" to c), base))
        assertEquals(listOf(Step.Both("x")), plan(mapOf("x" to a), mapOf("x" to b)))
    }
    @Test fun deletesTravelButAnEditBeatsADelete() {
        val base = mapOf("x" to Pairing(a, b))
        assertEquals(listOf(Step.DeleteHere("x")), plan(mapOf("x" to a), emptyMap(), base))
        assertEquals(listOf(Step.DeleteThere("x")), plan(emptyMap(), mapOf("x" to b), base))
        assertEquals(listOf(Step.Upload("x")), plan(mapOf("x" to c), emptyMap(), base))
        assertEquals(listOf(Step.Download("x")), plan(emptyMap(), mapOf("x" to c), base))
        assertEquals(listOf(Step.Forget("x")), plan(emptyMap(), emptyMap(), base))
    }
    @Test fun skippedPathsAreNeverDeleted() {
        val base = mapOf("big/x" to Pairing(a, b))
        assertEquals(emptyList<Step>(), plan(mapOf("big/x" to a), emptyMap(), base, skip = setOf("big")))
        assertEquals(emptyList<Step>(), plan(emptyMap(), mapOf("big/x" to b), base, skip = setOf("big/x")))
    }
    @Test fun foldersAreRemovedOnlyWhenNothingIsLeftInThem() {
        assertEquals(listOf(Step.RemoveDirThere("d/e"), Step.RemoveDirThere("d")), plan(emptyMap(), emptyMap(), cd = setOf("d", "d/e"), bd = setOf("d", "d/e")))
        assertEquals(listOf(Step.MakeDirHere("d"), Step.Download("d/x")), plan(emptyMap(), mapOf("d/x" to c), mapOf("d/x" to Pairing(a, b)), cd = setOf("d"), bd = setOf("d")))
        assertEquals(listOf(Step.DeleteHere("d/x"), Step.RemoveDirHere("d")), plan(mapOf("d/x" to a), emptyMap(), mapOf("d/x" to Pairing(a, b)), pd = setOf("d"), bd = setOf("d")))
    }
}
