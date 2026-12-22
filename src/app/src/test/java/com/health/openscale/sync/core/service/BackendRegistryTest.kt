package com.health.openscale.sync.core.service

import android.app.Application
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackendRegistryTest {
    private lateinit var context: Context
    private lateinit var prefs: android.content.SharedPreferences

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        prefs = context.getSharedPreferences("backend_order", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
    }

    @Test
    fun persistedMoveControlsRecreatedServiceOrder() {
        val original = BackendRegistry.create(context, prefs)
        val moved = BackendRegistry.move(prefs, original, 2, 0)
        val recreated = BackendRegistry.create(context, prefs)

        assertEquals("Health Connect Blood Glucose", moved.first().viewModel().getName())
        assertEquals(moved.map { it.viewModel().getName() }, recreated.map { it.viewModel().getName() })
    }

    @Test
    fun overviewShowsOneHealthConnectGroupAndMovesItTogether() {
        val original = BackendRegistry.create(context, prefs)
        val visible = BackendRegistry.visible(original)
        val target = visible.single { it.viewModel().getName() == "MQTT" }
        val healthConnect = visible.single { it is HealthConnectService }

        val reordered = BackendRegistry.moveVisible(prefs, original, healthConnect, target)
        val visibleReordered = BackendRegistry.visible(reordered)

        assertEquals(8, visible.size)
        assertEquals(listOf("MQTT", "Health Connect"), visibleReordered.take(2).map { it.viewModel().getName() })
        assertEquals(3, reordered.take(4).count(BackendRegistry::isHealthConnect))
    }

    @Test
    fun unknownStoredNamesDoNotDropNewBackends() {
        prefs.edit().putString(
            BackendRegistry.ORDER_KEY,
            "Folder Backup\u001fUnknown Backend\u001fHealth Connect"
        ).commit()

        val services = BackendRegistry.create(context, prefs)

        assertEquals("Folder Backup", services[0].viewModel().getName())
        assertEquals("Health Connect", services[1].viewModel().getName())
        assertEquals(10, services.size)
    }
}
