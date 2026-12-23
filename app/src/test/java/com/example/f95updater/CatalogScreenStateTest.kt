package com.example.f95updater

import org.junit.Assert.assertEquals
import org.junit.Test

class CatalogScreenStateTest {
    @Test
    fun repeatedDatabaseInstallAdvancesGenerationAndInvalidatesResults() {
        val state = CatalogScreenRetainedState()
        state.filteredCount = 1

        state.installDatabase("same-signature", 10, emptyList())
        val firstGeneration = state.databaseGeneration
        state.filteredCount = 1
        state.installDatabase("same-signature", 10, emptyList())

        assertEquals(firstGeneration + 1, state.databaseGeneration)
        assertEquals(0, state.filteredCount)
    }
}
