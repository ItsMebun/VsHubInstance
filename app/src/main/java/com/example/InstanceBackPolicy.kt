package com.example

/**
 * Pure Back-press decision policy for an active [InstanceActivity].
 *
 * WebView back/forward history is never navigated on Back: the workbench owns its own
 * navigation history, so with the keyboard closed a single Back always opens the exit prompt.
 */
object InstanceBackPolicy {
    enum class Action {
        IGNORE,
        DISMISS_EXIT_PROMPT,
        HIDE_IME,
        CLOSE_SIDEBAR_DRAWER,
        SHOW_EXIT_PROMPT
    }

    @Suppress("UNUSED_PARAMETER")
    fun decide(
        exitActionInFlight: Boolean,
        isExitPromptVisible: Boolean,
        isImeVisible: Boolean,
        isSidebarDrawerOpen: Boolean = false,
        hasOpenFolder: Boolean = false,
        webViewCanGoBack: Boolean = false
    ): Action = when {
        exitActionInFlight -> Action.IGNORE
        isExitPromptVisible -> Action.DISMISS_EXIT_PROMPT
        isImeVisible -> Action.HIDE_IME
        isSidebarDrawerOpen -> Action.CLOSE_SIDEBAR_DRAWER
        else -> Action.SHOW_EXIT_PROMPT
    }
}
