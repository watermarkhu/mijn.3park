package com.watermarkhu.mijn3park

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiSessionTest {

    @Test
    fun activeSessionKeyIsPerProductAndPlate() {
        val session = ActiveParkingSession(
            actionId = "1",
            productId = "product-a",
            plate = "GX472N",
        )
        assertEquals("product-a|GX472N", session.key)
    }

    @Test
    fun mockBackendKeepsMultipleActiveSessions() {
        val backend = MockBackend()
        val productId = "DEMO_PREPAID_100"
        val plates = backend.details(productId).members.map { it.plate }
        assertEquals(2, plates.size)

        val first = backend.start(productId, plates[0], null)
        val second = backend.start(productId, plates[1], null)

        val twoActive = backend.details(productId)
        assertEquals(2, twoActive.activeActions.size)
        assertEquals(setOf(first.id, second.id), twoActive.activeActions.map { it.id }.toSet())
        assertTrue(twoActive.members.all { it.active })

        backend.stopAction(productId, first.id)
        val oneActive = backend.details(productId)
        assertEquals(listOf(second.id), oneActive.activeActions.map { it.id })
        assertEquals(1, oneActive.members.count { it.active })
        assertNull(oneActive.activeActions.firstOrNull { it.id == first.id })
    }

    @Test
    fun mockBackendStartIsIdempotentPerPlate() {
        val backend = MockBackend()
        val productId = "DEMO_PREPAID_100"
        val plate = backend.details(productId).members.first().plate

        val first = backend.start(productId, plate, null)
        val again = backend.start(productId, plate, null)

        assertEquals(first.id, again.id)
        assertEquals(1, backend.details(productId).activeActions.size)
    }
}
