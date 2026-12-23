package com.p2p.meshify.feature.onboarding

import org.junit.Assert.assertEquals
import org.junit.Test

class WelcomeViewModelTest {

    @Test
    fun `uiState defaults to first of two pages`() {
        val vm = WelcomeViewModel()

        assertEquals(0, vm.uiState.value.currentPage)
        assertEquals(2, vm.uiState.value.totalPages)
    }

    @Test
    fun `onPageSelected updates the current page`() {
        val vm = WelcomeViewModel()

        vm.onPageSelected(1)

        assertEquals(1, vm.uiState.value.currentPage)
    }

    @Test
    fun `onPageSelected clamps above the last page`() {
        val vm = WelcomeViewModel()

        vm.onPageSelected(99)

        assertEquals(1, vm.uiState.value.currentPage)
    }

    @Test
    fun `onPageSelected clamps below the first page`() {
        val vm = WelcomeViewModel()

        vm.onPageSelected(1)
        vm.onPageSelected(-1)

        assertEquals(0, vm.uiState.value.currentPage)
    }
}
