package org.ninelym.togai.ui.status

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.ninelym.layla.billing.BillingState
import org.ninelym.layla.cloud.SyncState
import org.ninelym.layla.cognition.CognitionService
import org.ninelym.layla.memory.MemoryEntry
import org.robolectric.RobolectricTestRunner

/** The Status screen reports the app's live memory count, sync, billing, engine and notification state. */
@RunWith(RobolectricTestRunner::class)
class StatusAppSourcesTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Before
    fun setUp() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun memory(id: String) = MemoryEntry(id, "Note $id about gardening", null, null, emptyList(), 1, 1, null, 0, null)

    @Test
    fun `app numbers follow their sources`() {
        val memories = MutableStateFlow(listOf(memory("a")))
        val sync = MutableStateFlow(SyncState.DISABLED)
        val billing = MutableStateFlow(BillingState.DISCONNECTED)
        val cognition = CognitionService(folder.root.resolve("engine.json"))
        var allowed = false
        val vm = StatusViewModel(null, AppStatusSources(
            memories = memories, syncState = sync, lastSyncTime = MutableStateFlow(null), billingState = billing,
            cognition = cognition, notificationsAllowed = { allowed }
        ))
        fun <T> await(select: (AppStatus) -> T?): T = runBlocking {
            withTimeout(10_000) { var v: T? = null; vm.app.first { v = select(it); v != null }; v!! }
        }

        assertEquals(1, await { it.memories })
        assertEquals(false, vm.app.value.notificationsAllowed)
        assertEquals(0, await { it.engineAtoms })

        memories.value = listOf(memory("a"), memory("b"))
        sync.value = SyncState.CONNECTED
        billing.value = BillingState.CONNECTED
        assertEquals(2, await { it.memories })
        assertEquals(SyncState.CONNECTED, vm.app.value.syncState)
        assertEquals(BillingState.CONNECTED, vm.app.value.billingState)

        // Engine counts are re-measured when the engine changes
        runBlocking { cognition.syncMemories(memories.value) }
        await { s -> s.engineAtoms?.takeIf { it > 0 } }

        allowed = true
        vm.refreshNotifications()
        assertEquals(true, vm.app.value.notificationsAllowed)
    }

    @Test
    fun `notification permission is asked once on first launch`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
        org.robolectric.Shadows.shadowOf(context).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        assertEquals(true, org.ninelym.togai.ui.FirstLaunchPermissions.shouldAskNotifications(context))
        org.ninelym.togai.ui.FirstLaunchPermissions.markNotificationsAsked(context)
        assertEquals(false, org.ninelym.togai.ui.FirstLaunchPermissions.shouldAskNotifications(context))
    }
}
