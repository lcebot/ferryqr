package io.github.lcebot.ferryqr.openin

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModuleStateTest {
    private fun of(inScope: Boolean?, running: Boolean? = null, declined: Boolean = false, waiting: Boolean = false) =
        ModuleState.of(inScope, running, declined, waiting)

    @Test
    fun withoutServiceNothingIsKnown() {
        assertEquals(ModuleState.Unknown, of(inScope = null, waiting = true))
        assertEquals(ModuleState.NotDetected, of(inScope = null))
        // What a running copy did is the framework's to place; without it the state stays unknown.
        assertEquals(ModuleState.NotDetected, of(inScope = null, running = false, declined = true))
    }

    @Test
    fun frameworkPlacesTheApp() {
        assertEquals(ModuleState.OutOfScope, of(inScope = false, running = true))
        assertEquals(ModuleState.Enabled, of(inScope = true))
        assertEquals(ModuleState.Loaded, of(inScope = true, running = true))
        assertEquals(ModuleState.Outdated, of(inScope = true, running = false))
        assertEquals(ModuleState.Incompatible, of(inScope = true, running = false, declined = true))
    }

    @Test
    fun currentCodeOutweighsAnOldRefusal() {
        // A refusal belongs to the copy that made it; a restarted app runs current code.
        assertEquals(ModuleState.Loaded, of(inScope = true, running = true, declined = true))
        assertEquals(ModuleState.Enabled, of(inScope = true, declined = true))
    }

    @Test
    fun anOlderModuleServesUntilItDeclines() {
        assertTrue(ModuleState.Outdated.takesContent)
        assertFalse(ModuleState.Incompatible.takesContent)
        val ready = ModuleState.entries.filter { it.takesContent }.toSet()
        assertEquals(setOf(ModuleState.Enabled, ModuleState.Loaded, ModuleState.Outdated), ready)
    }
}
