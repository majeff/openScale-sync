package com.health.openscale.sync.core.service

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * 這裡同時定義服務註冊順序與使用者自訂的同步優先順序。
 * 上方的服務會先同步；所有即時、手動與背景流程都沿用此順序。
 */
object BackendRegistry {
    const val ORDER_KEY = "backendSyncOrder"
    private const val SEPARATOR = "\u001f"

    fun create(context: Context, prefs: SharedPreferences): List<ServiceInterface> = sort(
        listOf(
            HealthConnectService(context, prefs),
            HealthConnectPressureService(context, prefs),
            HealthConnectGlucoseService(context, prefs),
            MQTTService(context, prefs),
            WgerService(context, prefs),
            EndurainService(context, prefs),
            SparkyFitnessService(context, prefs),
            GoogleDriveService(context, prefs),
            InfluxDbService(context, prefs),
            WebhookService(context, prefs)
        ),
        prefs.getString(ORDER_KEY, null)
    )

    internal fun sort(services: List<ServiceInterface>, stored: String?): List<ServiceInterface> {
        val positions = stored.orEmpty().split(SEPARATOR).filter(String::isNotEmpty)
            .withIndex().associate { (index, name) -> name to index }
        return services.sortedBy { service ->
            positions[service.viewModel().getName()] ?: Int.MAX_VALUE
        }
    }

    fun move(prefs: SharedPreferences, services: List<ServiceInterface>, from: Int, to: Int): List<ServiceInterface> {
        if (from !in services.indices || to !in services.indices || from == to) return services
        val reordered = services.toMutableList().apply { add(to, removeAt(from)) }
        prefs.edit {
            putString(ORDER_KEY, reordered.joinToString(SEPARATOR) { it.viewModel().getName() })
        }
        return reordered
    }
}
