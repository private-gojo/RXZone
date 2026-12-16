package dev.rxzone.one.ui.apppicker

import android.app.Application
import dev.rxzone.one.vm.AppPickerViewModel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock

class AppPickerViewModelTest {

    @Test
    fun initialize_preservesChangesAfterFirstCall() {
        val viewModel = AppPickerViewModel(mock<Application>())

        viewModel.initialize(listOf("initial.package"))
        viewModel.toggleApp("added.package")
        viewModel.initialize(listOf("initial.package"))

        assertEquals(
            setOf("initial.package", "added.package"),
            viewModel.selectedPackages.value
        )
    }
}
