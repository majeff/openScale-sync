/*
 *  Copyright (C) 2025  olie.xdev <olie.xdev@googlemail.com>
 *
 *     This program is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     (at your option) any later version.
 *
 *     This program is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with this program.  If not, see <http://www.gnu.org/licenses/>
 *
 */
package com.health.openscale.sync.core.datatypes

import androidx.annotation.Keep
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import org.json.JSONArray
import java.io.IOException
import java.io.StringReader
import java.util.Date

/**
 * One generic measurement value. Self-describing so openScale-sync needs none of
 * openScale's internals.
 *
 * The type identifier is [identity] — a namespaced string openScale keeps stable across
 * installations and renames: `builtin.weight` (predefined), `ble.segmental.fat.left_arm`
 * (contributed by a scale), `user.schritte` (user-created). It is the only identifier
 * since API v3; entries without one are dropped by [parseList]. [unit] is a UCUM code
 * ("kg"/"%"/"cm"/"kcal"/"/min"/"Ohm"/""), and [value] is already in the canonical base
 * unit of its dimension.
 */
@Keep
data class OpenScaleMeasurementValue(
    val identity: String,
    val name: String,
    val unit: String,
    val isDerived: Boolean,
    val value: Float? = null,
    val text: String? = null
) {
    @Transient
    var source: String? = null

    /**
     * Stable backend field/key (InfluxDB fields, MQTT history columns, webhook keys):
     * strip the namespace, dots to underscores, lower-case — `builtin.weight` → `weight`,
     * `ble.ecw` → `ecw`, `user.schritte` → `schritte`. One rule for every type, stable
     * across installations. New clinical built-ins retain their namespace because older
     * openScale installations may already have a user type with the same column key.
     */
    fun backendKey(): String = if (identity in CLINICAL_IDENTITIES) identity
        else identity.substringAfter('.').replace('.', '_').lowercase()

    /** True when this value is the given predefined quantity, e.g. isBuiltin("BODY_FAT"). */
    fun isBuiltin(builtinKey: String): Boolean = identity == "builtin." + builtinKey.lowercase()

    companion object {
        private val CLINICAL_IDENTITIES = setOf(
            "builtin.systolic_pressure", "builtin.diastolic_pressure",
            "builtin.blood_glucose", "builtin.uric_acid", "builtin.glucose_meal_context"
        )

        /** Parses openScale's generic, self-describing value JSON (the "values"/"values_json"
         *  payload). Entries without an `identity` (pre-v3 peers) are skipped — the
         *  MIN_API_VERSION gate makes such payloads a misconfiguration, not a supported input. */
        fun parseList(json: String?): List<OpenScaleMeasurementValue> {
            if (json.isNullOrBlank()) return emptyList()
            return runCatching {
                val arr = JSONArray(json)
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.getJSONObject(i)
                    val identity = o.optString("identity", "")
                    if (identity.isBlank()) return@mapNotNull null
                    OpenScaleMeasurementValue(
                        identity = identity,
                        name = o.optString("name", ""),
                        unit = o.optString("unit", ""),
                        isDerived = o.optBoolean("isDerived", false),
                        value = if (o.has("value")) o.getDouble("value").toFloat() else null,
                        text = if (o.has("text")) o.optString("text") else null
                    ).apply { source = o.optString("source").takeIf { it.isNotBlank() } }
                }
            }.getOrElse { emptyList() }
        }

        fun parseRequiredList(json: String?): List<OpenScaleMeasurementValue> {
            require(!json.isNullOrBlank()) { "Measurement values are missing" }
            try {
                JsonReader(StringReader(json)).use { reader ->
                    reader.strictness = Strictness.STRICT
                    val identities = HashSet<String>()
                    val values = ArrayList<OpenScaleMeasurementValue>()
                    reader.beginArray()
                    while (reader.hasNext()) {
                        var identity: String? = null
                        var name = ""
                        var unit = ""
                        var derived = false
                        var number: Float? = null
                        var text: String? = null
                        var source: String? = null
                        val fields = HashSet<String>()
                        reader.beginObject()
                        while (reader.hasNext()) {
                            val field = reader.nextName()
                            require(fields.add(field)) { "Duplicate measurement field: $field" }
                            when (field) {
                                "identity", "name", "unit", "text", "source" -> {
                                    require(reader.peek() == JsonToken.STRING) { "Invalid measurement field: $field" }
                                    val value = reader.nextString()
                                    when (field) {
                                        "identity" -> identity = value
                                        "name" -> name = value
                                        "unit" -> unit = value
                                        "text" -> text = value
                                        "source" -> source = value
                                    }
                                }
                                "isDerived" -> {
                                    require(reader.peek() == JsonToken.BOOLEAN) { "Invalid measurement flag" }
                                    derived = reader.nextBoolean()
                                }
                                "value" -> {
                                    require(reader.peek() == JsonToken.NUMBER) { "Invalid measurement number" }
                                    val value = reader.nextDouble()
                                    require(value.isFinite() && value.toFloat().isFinite()) { "Non-finite measurement number" }
                                    number = value.toFloat()
                                }
                                else -> reader.skipValue()
                            }
                        }
                        reader.endObject()
                        require(!identity.isNullOrBlank() && identities.add(identity)) {
                            "Missing or duplicate measurement identity"
                        }
                        values.add(OpenScaleMeasurementValue(identity, name, unit, derived, number, text).apply {
                            this.source = source
                        })
                    }
                    reader.endArray()
                    require(reader.peek() == JsonToken.END_DOCUMENT) { "Trailing measurement data" }
                    return values
                }
            } catch (e: IOException) {
                throw IllegalArgumentException("Invalid measurement values", e)
            } catch (e: IllegalStateException) {
                throw IllegalArgumentException("Invalid measurement values", e)
            }
        }
    }
}

enum class RecordKind { INSTANT, INTERVAL, SESSION }

@Keep
data class OpenScaleMeasurement(
    val id: Int,
    val userId: Int,
    val date: Date,
    val weight: Float,
    // Optional metrics: null when openScale does not have the value (never a stand-in 0).
    val body_fat: Float?,
    val water: Float?,
    val muscle: Float?,
    val lbm: Float?,
    val bone: Float?,
    // Human-readable openScale user name; carried for multi-user routing/labelling
    // (MQTT topic uses the stable userId, this is for the JSON payload / HA display name).
    val username: String = "",
    // Generic, self-describing value set (all types incl. custom) — the single source of truth.
    // weight/fat/water/muscle above are convenience fields derived from it (see [fromValues]).
    val values: List<OpenScaleMeasurementValue> = emptyList(),
    // Where openScale got it from, as it encodes it (e.g. `provider:<package>/<backend>`); null
    // before openScale's provider API v4. Transient: MQTT publishes this class as JSON, and the
    // origin is for import bookkeeping, not part of what goes out.
    @Transient val source: String? = null,
    val endDate: Date? = null,
    val recordKind: RecordKind = RecordKind.INSTANT
) {

    /** [fromValues] defaults a missing `builtin.weight` to `0f`; this sentinel is not a measurement. */
    fun hasValidWeight(): Boolean = weight.isFinite() && weight > 0f

    companion object {
        /**
         * Builds a measurement from the generic value set, deriving the convenience weight/fat/
         * water/muscle fields: weight in kg (WEIGHT, canonical); fat/water/muscle as % (taken
         * directly when the value's unit is "%", otherwise converted from kg using the weight).
         * A missing optional value stays null, so no backend can pass it on as a measured 0; a
         * missing weight is 0. Only backends explicitly supporting weightless data may export it.
         */
        fun fromValues(
            id: Int, userId: Int, date: Date, username: String,
            values: List<OpenScaleMeasurementValue>, source: String? = null,
            endDate: Date? = null, recordKind: RecordKind = RecordKind.INSTANT
        ): OpenScaleMeasurement {
            val weight = values.firstOrNull { it.isBuiltin("WEIGHT") }?.value ?: 0f
            fun pct(key: String): Float? {
                val v = values.firstOrNull { it.isBuiltin(key) } ?: return null
                val value = v.value ?: return null
                return if (v.unit == "%") value else if (weight > 0f) value / weight * 100f else null
            }
            return OpenScaleMeasurement(
                id, userId, date, weight, pct("BODY_FAT"), pct("WATER"), pct("MUSCLE"), pct("LBM"), pct("BONE"), username, values, source, endDate, recordKind
            )
        }

        /** A canonical convenience metric: its openScale generic-value [key], UCUM [unit] and an
         *  [accessor] for the derived convenience field. Its wire/field name is [backendKey] (the key
         *  lower-cased), identical to [OpenScaleMeasurementValue.backendKey] and used uniformly by all
         *  backends. Single source of truth — backends derive their columns/fields from this list. */
        data class CanonicalMetric(
            val key: String,
            val unit: String,
            val accessor: (OpenScaleMeasurement) -> Float?
        ) {
            val backendKey: String get() = key.lowercase()
        }

        val CANONICAL_METRICS = listOf(
            CanonicalMetric("WEIGHT", "kg") { it.weight },
            CanonicalMetric("BODY_FAT", "%") { it.body_fat },
            CanonicalMetric("WATER", "%") { it.water },
            CanonicalMetric("MUSCLE", "%") { it.muscle },
        )
    }
}