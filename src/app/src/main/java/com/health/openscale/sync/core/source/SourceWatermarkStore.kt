package com.health.openscale.sync.core.source

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.health.openscale.sync.core.model.OpenScaleViewModel
import com.health.openscale.sync.core.service.CloudHealthRecordType

interface SourceWatermarkStore {
    fun get(sourceId: String, type: CloudHealthRecordType): Long?
    fun put(sourceId: String, type: CloudHealthRecordType, epochMs: Long)
    fun clear(sourceId: String)
}

class SharedPreferencesSourceWatermarkStore(
    private val preferences: SharedPreferences
) : SourceWatermarkStore {
    override fun get(sourceId: String, type: CloudHealthRecordType): Long? =
        preferences.getLong(key(sourceId, type), NO_WATERMARK).takeUnless { it == NO_WATERMARK }

    override fun put(sourceId: String, type: CloudHealthRecordType, epochMs: Long) {
        preferences.edit { putLong(key(sourceId, type), epochMs) }
    }

    override fun clear(sourceId: String) {
        val prefix = "$PREFIX$sourceId:"
        preferences.edit {
            preferences.all.keys.filter { it.startsWith(prefix) }.forEach(::remove)
        }
    }

    private fun key(sourceId: String, type: CloudHealthRecordType) = "$PREFIX$sourceId:${type.name}"

    companion object {
        private const val PREFIX = "sourceWatermark:"
        private const val NO_WATERMARK = -1L

        fun create(context: Context) = SharedPreferencesSourceWatermarkStore(
            context.getSharedPreferences(OpenScaleViewModel.SETTINGS_FILE, Context.MODE_PRIVATE)
        )
    }
}
