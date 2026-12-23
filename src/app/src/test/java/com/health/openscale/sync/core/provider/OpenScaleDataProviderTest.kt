/*
 * Copyright (C) 2026 openScale contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package com.health.openscale.sync.core.provider

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import com.health.openscale.sync.core.datatypes.OpenScaleUser
import com.health.openscale.sync.core.datatypes.RecordKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

class CapturingMeasurementProvider : ContentProvider() {
    lateinit var lastValues: ContentValues
    var failWrite = false
    var columns = arrayOf("_ID", "datetime", "values_json")
    var rows: List<Array<Any?>> = emptyList()
    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor =
        MatrixCursor(columns).apply { rows.forEach { addRow(it) } }
    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        if (failWrite) throw SecurityException("provider denied write")
        lastValues = ContentValues(requireNotNull(values))
        return null
    }
    override fun update(uri: Uri, values: ContentValues?, selection: String?,
        selectionArgs: Array<out String>?): Int {
        if (failWrite) throw SecurityException("provider denied write")
        lastValues = ContentValues(requireNotNull(values))
        return 1
    }
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OpenScaleDataProviderTest {
    @Test
    fun incompleteSnapshotsAreRejectedEvenAfterValidRowsOrWithNoRows() {
        val context = RuntimeEnvironment.getApplication()
        val receiver = Robolectric.buildContentProvider(CapturingMeasurementProvider::class.java).create().get()
        ShadowContentResolver.registerProviderInternal("com.health.openscale.provider", receiver)
        val provider = OpenScaleDataProvider(context, context.getSharedPreferences("provider_test", Context.MODE_PRIVATE), "com.health.openscale")
        val user = OpenScaleUser(1, "Alice")

        fun rejects(block: () -> Unit) {
            try {
                block()
                org.junit.Assert.fail("Expected incomplete snapshot to be rejected")
            } catch (_: OpenScaleUnavailableException) {
            }
        }

        receiver.rows = listOf(arrayOf(1, 1000L, "[]"), arrayOf(2, 2000L, "[{}]"))
        rejects { provider.getMeasurements(user) }
        receiver.rows = listOf(arrayOf(1, 1000L, null))
        rejects { provider.getMeasurements(user) }
        receiver.rows = listOf(arrayOf(1, "bad time", "[]"))
        rejects { provider.getMeasurements(user) }
        receiver.rows = listOf(arrayOf(1, 1000L, "[]"), arrayOf(1, 2000L, "[]"))
        rejects { provider.getMeasurements(user) }
        receiver.columns = arrayOf("_ID", "datetime")
        receiver.rows = emptyList()
        rejects { provider.getMeasurements(user) }
        receiver.columns = arrayOf("_ID")
        rejects { provider.getUsers() }
        receiver.columns = arrayOf("_ID", "username")
        receiver.rows = listOf(arrayOf(1, "Alice"), arrayOf(null, "Bob"))
        rejects { provider.getUsers() }
        receiver.rows = listOf(arrayOf(1, "Alice"), arrayOf(1, "Bob"))
        rejects { provider.getUsers() }

        receiver.columns = arrayOf("_ID", "datetime", "values_json")
        receiver.rows = listOf(arrayOf(1, 1000L, "[]"))
        assertTrue(provider.getMeasurements(user).single().values.isEmpty())
        receiver.rows = emptyList()
        assertTrue(provider.getMeasurements(user).isEmpty())
    }

    @Test
    fun weightlessWritesOmitWeightWhileLegacyWritesKeepIt() {
        val context = RuntimeEnvironment.getApplication()
        val receiver = Robolectric.buildContentProvider(CapturingMeasurementProvider::class.java).create().get()
        ShadowContentResolver.registerProviderInternal("com.health.openscale.provider", receiver)
        val prefs = context.getSharedPreferences("provider_test", Context.MODE_PRIVATE)
        val provider = OpenScaleDataProvider(context, prefs, "com.health.openscale")
        val json = """[{"identity":"builtin.blood_glucose","value":100}]"""

        assertTrue(provider.insertMeasurement(1, 1000, null, valuesJson = json))
        assertFalse(receiver.lastValues.containsKey("weight"))
        assertEquals(json, receiver.lastValues.getAsString("values_json"))
        assertTrue(provider.updateMeasurement(1, 1000, null, valuesJson = json, source = "pressure"))
        assertFalse(receiver.lastValues.containsKey("weight"))
        assertEquals("pressure", receiver.lastValues.getAsString("source"))
        assertTrue(provider.insertMeasurement(1, 2000, 70f))
        assertEquals(70f, receiver.lastValues.getAsFloat("weight"), 0f)
    }

    @Test
    fun intervalTimingRoundTripsWithoutAWeight() {
        val context = RuntimeEnvironment.getApplication()
        val receiver = Robolectric.buildContentProvider(CapturingMeasurementProvider::class.java).create().get()
        ShadowContentResolver.registerProviderInternal("com.health.openscale.provider", receiver)
        val provider = OpenScaleDataProvider(context, context.getSharedPreferences("provider_test", Context.MODE_PRIVATE), "com.health.openscale")

        assertTrue(provider.insertMeasurement(
            1, 1000, null, valuesJson = "[]", endMs = 2000, recordKind = RecordKind.INTERVAL
        ))
        assertEquals(2000L, receiver.lastValues.getAsLong("end_timestamp"))
        assertEquals("INTERVAL", receiver.lastValues.getAsString("record_kind"))

        receiver.columns = arrayOf("_ID", "datetime", "end_timestamp", "record_kind", "values_json")
        receiver.rows = listOf(arrayOf(1, 1000L, 2000L, "INTERVAL", "[]"))
        val restored = provider.getMeasurements(OpenScaleUser(1, "Alice")).single()
        assertEquals(2000L, restored.endDate?.time)
        assertEquals(RecordKind.INTERVAL, restored.recordKind)
    }

    @Test
    fun providerWriteExceptionsAreNotReportedAsUnchanged() {
        val context = RuntimeEnvironment.getApplication()
        val receiver = Robolectric.buildContentProvider(CapturingMeasurementProvider::class.java).create().get()
        ShadowContentResolver.registerProviderInternal("com.health.openscale.provider", receiver)
        val prefs = context.getSharedPreferences("provider_test", Context.MODE_PRIVATE)
        val provider = OpenScaleDataProvider(context, prefs, "com.health.openscale")
        receiver.failWrite = true

        for (write in listOf<() -> Boolean>(
            { provider.insertMeasurement(1, 1000, 70f) },
            { provider.updateMeasurement(1, 1000, 70f) }
        )) {
            try {
                write()
                org.junit.Assert.fail("Expected provider exception")
            } catch (e: SecurityException) {
                assertEquals("provider denied write", e.message)
            }

        }
    }

    @Test
    fun snapshotPreservesPerValueSource() {
        val context = RuntimeEnvironment.getApplication()
        val receiver = Robolectric.buildContentProvider(CapturingMeasurementProvider::class.java).create().get()
        ShadowContentResolver.registerProviderInternal("com.health.openscale.provider", receiver)
        val provider = OpenScaleDataProvider(context, context.getSharedPreferences("provider_test", Context.MODE_PRIVATE), "com.health.openscale")
        val source = "provider:com.health.openscale.sync/Health Connect Blood Pressure"
        receiver.rows = listOf(arrayOf(1, 1000L,
            """[{"identity":"builtin.systolic_pressure","value":120,"source":"$source"}]"""))

        assertEquals(source, provider.getMeasurements(OpenScaleUser(1, "Alice")).single().values.single().source)
    }
}
