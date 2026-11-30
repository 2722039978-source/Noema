package dev.noema.cua

import dev.noema.skills.SessionScope
import dev.noema.skills.TurnRef
import org.junit.Assert.*
import org.junit.Test

class CuaTaskAuthorizationTest {
    private val owner = SessionScope.Persistent(TurnRef("conversation", "turn", "run"))

    @Test fun openedChatBindsOnlyItsPageAndExactRegisteredTurn() {
        val pending = CuaTaskAuthorization("visible-page", "conversation")
        assertFalse(pending.owns(owner))
        assertNull(pending.bind("another-page", "conversation", owner))
        val other = owner.copy(turn = owner.turn.copy(conversationId = "another-conversation"))
        assertNull(pending.bind("visible-page", "another-conversation", other))
        assertNull(pending.bind("visible-page", "conversation", other))

        val bound = checkNotNull(pending.bind("visible-page", "conversation", owner))
        assertTrue(bound.owns(owner))
        assertFalse(bound.owns(other))
        assertFalse(bound.owns(SessionScope.Ephemeral(owner.turn)))
        assertFalse(bound.owns(owner.copy(turn = owner.turn.copy(turnId = "another-turn"))))
        assertFalse(bound.owns(owner.copy(turn = owner.turn.copy(runId = "another-run"))))
        assertNull(bound.bind("visible-page", "conversation", owner))
    }

    @Test fun homeCanOnlyBindThroughItsOwnVisibleRegistration() {
        val home = CuaTaskAuthorization("home-instance", null)
        assertNull(home.bind("another-home", null, owner))
        assertNull(home.bind("home-instance", "conversation", owner))
        assertTrue(checkNotNull(home.bind("home-instance", null, owner)).owns(owner))
    }

    @Test fun theBoundTurnRequiresTheModelProfileTheUserSawAtArming() {
        val pending = CuaTaskAuthorization("visible-page", "conversation", modelBinding = "profile-or-origin-digest")
        assertNull(pending.bind("visible-page", "conversation", owner, modelBinding = "changed-profile"))
        assertNull(pending.bind("visible-page", "conversation", owner))
        assertTrue(checkNotNull(pending.bind("visible-page", "conversation", owner, "profile-or-origin-digest")).owns(owner))
    }

    @Test fun aFreshVisibleTurnInTheSameConversationCanRebindToTheNewlySelectedModel() {
        val bound = checkNotNull(CuaTaskAuthorization("home-instance", null, modelBinding = "first")
            .bind("home-instance", null, owner, "first"))
        val next = SessionScope.Persistent(TurnRef("conversation", "next-turn", "next-run"))
        val rebound = checkNotNull(bound.bind("reopened-page", "conversation", next, "second"))
        assertEquals("second", rebound.modelBinding)
        assertTrue(rebound.owns(next))
        assertFalse(rebound.owns(owner))
        assertNull(rebound.bind("reopened-page", "conversation", owner, "first"))
        val stranger = next.copy(turn = next.turn.copy(conversationId = "another"))
        assertNull(rebound.bind("other-page", "another", stranger, "second"))
    }
}
