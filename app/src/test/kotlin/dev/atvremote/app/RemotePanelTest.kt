package dev.atvremote.app

import dev.atvremote.app.RemotePanel.APPS
import dev.atvremote.app.RemotePanel.KEYBOARD
import dev.atvremote.app.RemotePanel.REMOTE
import org.junit.Assert.*
import org.junit.Test

class RemotePanelTest {
    @Test fun switchingToolsReplacesThePreviousPanelAndSecondTapClosesIt() {
        val keyboard = UiState().togglePanel(KEYBOARD)
        assertEquals(KEYBOARD, keyboard.panel)
        val grid = keyboard.togglePanel(APPS)
        assertEquals(APPS, grid.panel)
        assertEquals(REMOTE, grid.togglePanel(APPS).panel)
        assertEquals(KEYBOARD, grid.togglePanel(KEYBOARD).panel)
        assertEquals(REMOTE, keyboard.togglePanel(KEYBOARD).panel)
    }

    @Test fun focusUpdatesDoNotStealTheGridOrReopenADismissedKeyboard() {
        val typing = UiState().withTextFocus("")
        assertTrue(typing.textFieldFocused)
        assertEquals(KEYBOARD, typing.panel)
        val grid = typing.togglePanel(APPS).withTextFocus("new")
        assertEquals("new", grid.fieldText)
        assertEquals(APPS, grid.panel)
        assertEquals(APPS, grid.withTextFocus(null).panel)
        assertEquals(REMOTE, typing.togglePanel(KEYBOARD).withTextFocus("text").panel)
        assertEquals(REMOTE, typing.withTextFocus(null).panel)
        assertEquals(KEYBOARD, grid.withTextFocus(null).withTextFocus("").panel)
    }

    @Test fun keyboardTakesPriorityOverLandscapeGrid() {
        assertEquals(REMOTE, REMOTE.forLayout(false))
        assertEquals(APPS, REMOTE.forLayout(true))
        assertEquals(KEYBOARD, KEYBOARD.forLayout(true))
        assertEquals(KEYBOARD, KEYBOARD.forLayout(false))
        assertEquals(APPS, APPS.forLayout(false))
    }
}
