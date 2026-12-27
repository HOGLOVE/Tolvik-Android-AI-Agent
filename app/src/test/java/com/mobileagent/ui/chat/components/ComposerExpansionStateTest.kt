package com.mobileagent.ui.chat.components

import org.junit.Assert.assertEquals
import org.junit.Test

class ComposerExpansionStateTest {

    @Test
    fun persistentContentAlwaysKeepsComposerExpanded() {
        assertEquals(
            ComposerExpansionState.EXPANDED,
            resolveComposerExpansionState(
                hasPersistentContent = true,
                collapseRequested = true,
                imeVisible = false,
                inputFocused = false,
                plusPanelOpen = false,
                optionsOpen = false,
                running = true
            )
        )
    }

    @Test
    fun collapseWaitsUntilImeAndFocusAreReleased() {
        val state = resolveComposerExpansionState(
            hasPersistentContent = false,
            collapseRequested = true,
            imeVisible = true,
            inputFocused = false,
            plusPanelOpen = false,
            optionsOpen = false,
            running = false
        )
        assertEquals(ComposerExpansionState.COLLAPSING, state)
    }

    @Test
    fun completedCollapseUsesRunningCompactStateWhenTaskIsActive() {
        val state = resolveComposerExpansionState(
            hasPersistentContent = false,
            collapseRequested = true,
            imeVisible = false,
            inputFocused = false,
            plusPanelOpen = false,
            optionsOpen = false,
            running = true
        )
        assertEquals(ComposerExpansionState.RUNNING_COMPACT, state)
    }

    @Test
    fun activeInputOrAuxiliaryPanelExpandsComposer() {
        listOf(
            Triple(true, false, false),
            Triple(false, true, false),
            Triple(false, false, true)
        ).forEach { (focused, plusOpen, optionsOpen) ->
            assertEquals(
                ComposerExpansionState.EXPANDED,
                resolveComposerExpansionState(
                    hasPersistentContent = false,
                    collapseRequested = false,
                    imeVisible = false,
                    inputFocused = focused,
                    plusPanelOpen = plusOpen,
                    optionsOpen = optionsOpen,
                    running = false
                )
            )
        }
    }

    @Test
    fun idleAndRunningComposerUseTheirCompactStates() {
        fun resolve(running: Boolean) = resolveComposerExpansionState(
            hasPersistentContent = false,
            collapseRequested = false,
            imeVisible = false,
            inputFocused = false,
            plusPanelOpen = false,
            optionsOpen = false,
            running = running
        )
        assertEquals(ComposerExpansionState.COLLAPSED, resolve(running = false))
        assertEquals(ComposerExpansionState.RUNNING_COMPACT, resolve(running = true))
    }

    @Test
    fun imeAnimationStartCollapsesEmptyComposerImmediately() {
        assertEquals(
            true,
            shouldCollapseComposerOnImeAnimation(
                previousImeBottom = 720,
                currentImeBottom = 684,
                hasPersistentContent = false,
                auxiliaryPanelOpen = false
            )
        )
    }

    @Test
    fun imeAnimationStartKeepsComposerWhenContentOrPanelExists() {
        assertEquals(
            false,
            shouldCollapseComposerOnImeAnimation(
                previousImeBottom = 720,
                currentImeBottom = 684,
                hasPersistentContent = true,
                auxiliaryPanelOpen = false
            )
        )
        assertEquals(
            false,
            shouldCollapseComposerOnImeAnimation(
                previousImeBottom = 720,
                currentImeBottom = 684,
                hasPersistentContent = false,
                auxiliaryPanelOpen = true
            )
        )
    }

    @Test
    fun imeMustActuallyBeginDecreasingBeforeAutoCollapse() {
        assertEquals(
            false,
            shouldCollapseComposerOnImeAnimation(
                previousImeBottom = 0,
                currentImeBottom = 0,
                hasPersistentContent = false,
                auxiliaryPanelOpen = false
            )
        )
        assertEquals(
            false,
            shouldCollapseComposerOnImeAnimation(
                previousImeBottom = 680,
                currentImeBottom = 720,
                hasPersistentContent = false,
                auxiliaryPanelOpen = false
            )
        )
        assertEquals(
            false,
            shouldCollapseComposerOnImeAnimation(
                previousImeBottom = 720,
                currentImeBottom = 720,
                hasPersistentContent = false,
                auxiliaryPanelOpen = false
            )
        )
    }

    @Test
    fun outsideInteractionCollapsesOnlyAnEmptyExpandedComposer() {
        assertEquals(
            true,
            shouldAutoCollapseComposerOnOutsideInteraction(
                hasPersistentContent = false,
                isExpanded = true
            )
        )
        assertEquals(
            false,
            shouldAutoCollapseComposerOnOutsideInteraction(
                hasPersistentContent = true,
                isExpanded = true
            )
        )
        assertEquals(
            false,
            shouldAutoCollapseComposerOnOutsideInteraction(
                hasPersistentContent = false,
                isExpanded = false
            )
        )
    }

    @Test
    fun collapsingStateSwitchesToCompactLayoutImmediately() {
        assertEquals(false, isComposerVisuallyExpanded(ComposerExpansionState.COLLAPSING))
        assertEquals(true, isComposerVisuallyExpanded(ComposerExpansionState.EXPANDING))
        assertEquals(true, isComposerVisuallyExpanded(ComposerExpansionState.EXPANDED))
        assertEquals(false, isComposerVisuallyExpanded(ComposerExpansionState.COLLAPSED))
        assertEquals(false, isComposerVisuallyExpanded(ComposerExpansionState.RUNNING_COMPACT))
    }

    @Test
    fun runningWithEmptyInputShowsPauseAction() {
        assertEquals(
            ComposerPrimaryAction.PAUSE,
            resolveComposerPrimaryAction(
                running = true,
                hasSendableContent = false,
                enabled = true
            )
        )
    }

    @Test
    fun runningWithTypedContentSwitchesSamePrimaryActionToSend() {
        assertEquals(
            ComposerPrimaryAction.SEND,
            resolveComposerPrimaryAction(
                running = true,
                hasSendableContent = true,
                enabled = true
            )
        )
    }

    @Test
    fun runningWithAttachmentAlsoSwitchesPrimaryActionToSend() {
        assertEquals(
            ComposerPrimaryAction.SEND,
            resolveComposerPrimaryAction(
                running = true,
                hasSendableContent = true,
                enabled = true
            )
        )
    }

    @Test
    fun idleEmptyComposerShowsVoiceAction() {
        assertEquals(
            ComposerPrimaryAction.VOICE,
            resolveComposerPrimaryAction(
                running = false,
                hasSendableContent = false,
                enabled = true
            )
        )
    }

    @Test
    fun disabledComposerStaysDisabledEvenWithoutContent() {
        assertEquals(
            ComposerPrimaryAction.DISABLED,
            resolveComposerPrimaryAction(
                running = false,
                hasSendableContent = false,
                enabled = false
            )
        )
        assertEquals(
            ComposerPrimaryAction.DISABLED,
            resolveComposerPrimaryAction(
                running = false,
                hasSendableContent = true,
                enabled = false
            )
        )
    }

    @Test
    fun disabledComposerKeepsRunningActionsUnchanged() {
        assertEquals(
            ComposerPrimaryAction.PAUSE,
            resolveComposerPrimaryAction(
                running = true,
                hasSendableContent = false,
                enabled = false
            )
        )
        assertEquals(
            ComposerPrimaryAction.DISABLED,
            resolveComposerPrimaryAction(
                running = true,
                hasSendableContent = true,
                enabled = false
            )
        )
    }

    @Test
    fun idleComposerWithContentUsesSendAction() {
        assertEquals(
            ComposerPrimaryAction.SEND,
            resolveComposerPrimaryAction(
                running = false,
                hasSendableContent = true,
                enabled = true
            )
        )
    }

}
