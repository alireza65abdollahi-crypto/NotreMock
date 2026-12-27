package com.notremock.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import com.notremock.app.MainActivity
import com.notremock.app.R
import com.notremock.app.core.location.MockLocationEngine
import com.notremock.app.core.location.MockState
import com.notremock.app.core.privacy.OemGuideHelper
import com.notremock.app.data.db.CityDatabaseHelper
import com.notremock.app.data.prefs.PreferencesRepository
import com.notremock.app.service.MockForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class NotreMockWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                for (id in appWidgetIds) {
                    val views = buildViews(context)
                    appWidgetManager.updateAppWidget(id, views)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_WIDGET_TOGGLE -> {
                val pendingResult = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val current = MockState.state.value
                        if (current.isRunning) {
                            MockForegroundService.stop(context)
                        } else {
                            startCityFromWidget(context, cityId = null)
                        }
                        refreshAllSync(context)
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            ACTION_WIDGET_SELECT_CITY -> {
                val cityId = intent.getLongExtra(EXTRA_CITY_ID, -1L)
                if (cityId <= 0L) return
                val pendingResult = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        startCityFromWidget(context, cityId = cityId)
                        refreshAllSync(context)
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
        }
    }

    private suspend fun startCityFromWidget(context: Context, cityId: Long?) {
        val repo = PreferencesRepository(context)
        val db = CityDatabaseHelper(context)
        val settings = repo.getCurrentSettings()
        val targetId = cityId ?: settings.selectedCityId
        val city = db.getCityById(targetId)

        if (city != null) {
            repo.selectCity(city)
        }

        val canStart = MockLocationEngine.hasLocationPermission(context) &&
            OemGuideHelper.isDeviceLocationEnabled(context) &&
            MockLocationEngine.isMockAppSelected(context)

        if (!canStart) {
            context.startActivity(
                Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
            )
            return
        }

        val started = runCatching {
            MockForegroundService.start(context, targetId)
        }.isSuccess

        if (!started) {
            // Android 14/15 may block starting location FGS directly from background widget
            context.startActivity(
                Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    putExtra(MainActivity.EXTRA_AUTO_START_ON_OPEN, true)
                }
            )
        }
    }

    companion object {
        const val ACTION_WIDGET_TOGGLE = "com.notremock.app.ACTION_WIDGET_TOGGLE"
        const val ACTION_WIDGET_SELECT_CITY = "com.notremock.app.ACTION_WIDGET_SELECT_CITY"
        const val EXTRA_CITY_ID = "extra_widget_city_id"

        fun refreshAll(context: Context) {
            CoroutineScope(Dispatchers.IO).launch {
                refreshAllSync(context)
            }
        }

        private suspend fun refreshAllSync(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, NotreMockWidgetProvider::class.java))
            if (ids.isEmpty()) return
            val views = buildViews(context)
            for (id in ids) {
                manager.updateAppWidget(id, views)
            }
        }

        private suspend fun buildViews(context: Context): RemoteViews {
            val lctx = ContextCompat.getContextForLanguage(context)
            val locales = lctx.resources.configuration.locales
            val isPersian = !locales.isEmpty && locales[0]?.language == "fa"
            val runtime = MockState.state.value
            val repo = PreferencesRepository(context)
            val db = CityDatabaseHelper(context)
            val settings = repo.getCurrentSettings()

            val activeCity = runtime.activeCity ?: db.getCityById(settings.selectedCityId)
            val quickCities = db.getCitiesByIds(settings.favoriteCityIds.take(4))

            val statusText = when {
                runtime.isRunning && runtime.isPaused -> lctx.getString(R.string.status_paused, runtime.pausedByPackage ?: "")
                runtime.isRunning -> lctx.getString(R.string.status_active)
                else -> lctx.getString(R.string.status_inactive)
            }

            val cityText = if (activeCity != null) {
                "${activeCity.displayName(isPersian)} • ${activeCity.formattedUtcOffset()}"
            } else {
                lctx.getString(R.string.no_city_selected)
            }

            val openAppIntent = PendingIntent.getActivity(
                context, 501,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val toggleIntent = PendingIntent.getBroadcast(
                context, 502,
                Intent(context, NotreMockWidgetProvider::class.java).setAction(ACTION_WIDGET_TOGGLE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            return RemoteViews(context.packageName, R.layout.widget_notremock).apply {
                setTextViewText(R.id.widget_status, statusText)
                setTextViewText(R.id.widget_city, cityText)
                setTextViewText(
                    R.id.widget_toggle_btn,
                    lctx.getString(if (runtime.isRunning) R.string.widget_stop else R.string.widget_start)
                )
                setInt(
                    R.id.widget_toggle_btn,
                    "setBackgroundResource",
                    if (runtime.isRunning) R.drawable.widget_btn_stop else R.drawable.widget_btn_start
                )
                setInt(
                    R.id.widget_icon,
                    "setColorFilter",
                    when {
                        runtime.isRunning && runtime.isPaused -> Color.parseColor("#F59E0B")
                        runtime.isRunning -> Color.parseColor("#10B981")
                        else -> Color.parseColor("#94A3B8")
                    }
                )
                setOnClickPendingIntent(R.id.widget_header, openAppIntent)
                setOnClickPendingIntent(R.id.widget_toggle_btn, toggleIntent)

                val buttonIds = listOf(
                    R.id.widget_city_btn_1,
                    R.id.widget_city_btn_2,
                    R.id.widget_city_btn_3,
                    R.id.widget_city_btn_4
                )

                setViewVisibility(R.id.widget_row_cities_1, if (quickCities.isNotEmpty()) View.VISIBLE else View.GONE)
                setViewVisibility(R.id.widget_row_cities_2, if (quickCities.size > 2) View.VISIBLE else View.GONE)

                buttonIds.forEachIndexed { index, viewId ->
                    val slotCity = quickCities.getOrNull(index)
                    if (slotCity == null) {
                        setViewVisibility(viewId, View.GONE)
                    } else {
                        setViewVisibility(viewId, View.VISIBLE)
                        setTextViewText(viewId, slotCity.displayName(isPersian))
                        val isCurrent = activeCity?.id == slotCity.id
                        setInt(
                            viewId,
                            "setBackgroundResource",
                            if (isCurrent) R.drawable.widget_chip_active else R.drawable.widget_chip_idle
                        )
                        val cityIntent = PendingIntent.getBroadcast(
                            context,
                            510 + index,
                            Intent(context, NotreMockWidgetProvider::class.java).apply {
                                action = ACTION_WIDGET_SELECT_CITY
                                putExtra(EXTRA_CITY_ID, slotCity.id)
                            },
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                        )
                        setOnClickPendingIntent(viewId, cityIntent)
                    }
                }
            }
        }
    }
}
