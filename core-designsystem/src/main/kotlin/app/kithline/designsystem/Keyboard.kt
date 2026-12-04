package app.kithline.designsystem

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController

/** Returns a function that closes the keyboard and leaves the text field, for after "Save". */
@Composable
fun rememberKeyboardDismisser(): () -> Unit {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    return {
        keyboard?.hide()
        focus.clearFocus(force = true)
    }
}
