package com.mehdi.analogclock

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import java.util.Calendar
import java.util.TimeZone

class ClockWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        update(context, manager, ids)
        schedule(context)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        manager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        super.onAppWidgetOptionsChanged(context, manager, appWidgetId, newOptions)
        update(context, manager, intArrayOf(appWidgetId))
    }

    override fun onEnabled(context: Context) {
        refreshAll(context)
    }

    override fun onDisabled(context: Context) {
        try {
            (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
                .cancel(pendingIntent(context))
        } catch (_: Exception) {}
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_REFRESH -> {
                try {
                    IrimoWeatherData.refreshIfNeeded(context, force = true)
                } catch (_: Exception) {}
                refreshAll(context)
            }
            ACTION_TICK,
            Intent.ACTION_USER_PRESENT,
            Intent.ACTION_SCREEN_ON,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_BOOT_COMPLETED -> refreshAll(context)
        }
    }

    companion object {
        private const val TAG = "ClockWidget"
        private const val ACTION_TICK = "com.mehdi.analogclock.TICK"
        private const val ACTION_REFRESH = "com.mehdi.analogclock.REFRESH"
        private const val ACTION_WEATHER_CLICK = "com.mehdi.analogclock.WEATHER_CLICK"
        private const val PREFS = "clock_widget_prefs"

        private fun pd(n: Int): String = SolarCalculator.toPersianDigits(n.toString())
        private fun pd(s: String): String = SolarCalculator.toPersianDigits(s)

        private fun refreshAll(context: Context) {
            try {
                val manager = AppWidgetManager.getInstance(context)
                val ids = manager.getAppWidgetIds(
                    ComponentName(context, ClockWidgetProvider::class.java)
                )
                if (ids.isNotEmpty()) {
                    update(context, manager, ids)
                    schedule(context)
                }
            } catch (e: Exception) {
                Log.e(TAG, "refreshAll", e)
            }
        }

        fun update(context: Context, manager: AppWidgetManager, ids: IntArray) {
            if (ids.isEmpty()) return

            val views = RemoteViews(context.packageName, R.layout.widget_clock)

            try {
                val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val showJalali = p.getBoolean("show_jalali", true)
                val showGregorian = p.getBoolean("show_gregorian", true)
                val showSolar = p.getBoolean("show_solar", true)
                val use24h = p.getBoolean("use_24h", true)
                val backgroundAlpha = p.getFloat("background_alpha", 100f).coerceIn(0f, 100f)

                val lat = p.getString("location_lat", null)?.toDoubleOrNull() ?: SolarCalculator.LATITUDE
                val lon = p.getString("location_lon", null)?.toDoubleOrNull() ?: SolarCalculator.LONGITUDE

                val cal = Calendar.getInstance(TimeZone.getTimeZone(SolarCalculator.TIME_ZONE))
                val year = cal.get(Calendar.YEAR)
                val dayOfYear = cal.get(Calendar.DAY_OF_YEAR)
                val month = cal.get(Calendar.MONTH) + 1
                val day = cal.get(Calendar.DAY_OF_MONTH)
                val hour = cal.get(Calendar.HOUR_OF_DAY)
                val minute = cal.get(Calendar.MINUTE)
                val dayOfWeek = cal.get(Calendar.DAY_OF_WEEK)

                // Background
                val alpha = ((backgroundAlpha / 100f) * 255f).toInt().coerceIn(0, 255)
                views.setInt(R.id.widget_root, "setBackgroundColor", Color.argb(alpha, 11, 15, 23))

                // Per-element font sizes (0 means keep XML default)
                fun applySize(viewId: Int, key: String, defaultSize: Float) {
                    val configured = p.getFloat(key, 0f)
                    val size = if (configured > 0f) configured else defaultSize
                    views.setTextViewTextSize(
                        viewId,
                        android.util.TypedValue.COMPLEX_UNIT_SP,
                        size
                    )
                }
                applySize(R.id.tv_time, "digital_clock_size", 34f)
                applySize(R.id.tv_condition, "condition_size", 10f)
                applySize(R.id.tv_weather_status, "weather_status_size", 9f)
                applySize(R.id.tv_meta, "meta_size", 8f)
                applySize(R.id.tv_dates, "date_size", 9f)
                applySize(R.id.tv_solar, "label_size", 9f)

                // Clock time
                val timeText = if (use24h) {
                    pd("%02d:%02d".format(hour, minute))
                } else {
                    val h12 = when {
                        hour == 0 -> 12
                        hour > 12 -> hour - 12
                        else -> hour
                    }
                    pd("%d:%02d".format(h12, minute))
                }
                views.setTextViewText(R.id.tv_time, timeText)

                // Weather from IRIMO
                val irimo = try { IrimoWeatherData.read(context) } catch (_: Exception) { null }
                IrimoWeatherData.refreshIfNeeded(context, force = irimo == null)

                if (irimo != null) {
                    // خط اصلی هوا: دما + وضعیت + باد
                    val mainParts = mutableListOf<String>()
                    mainParts.add("${pd(irimo.temperature)}°")
                    if (irimo.weatherCondition.isNotBlank()) {
                        mainParts.add(irimo.weatherCondition)
                    }
                    if (irimo.windCondition.isNotBlank()) {
                        mainParts.add("باد ${irimo.windCondition}")
                    } else if (irimo.windKilometersPerHour >= 0) {
                        mainParts.add("${pd(irimo.windKilometersPerHour)}km/h")
                    }
                    views.setTextViewText(R.id.tv_condition, mainParts.joinToString("  ·  "))

                    // جزئیات: کمینه/بیشینه + دید
                    val detailParts = mutableListOf<String>()
                    if (irimo.minimum >= 0 && irimo.maximum >= 0) {
                        detailParts.add("${pd(irimo.minimum)}°/${pd(irimo.maximum)}°")
                    }
                    if (irimo.visibilityMeters >= 0) {
                        detailParts.add("دید ${pd(irimo.visibilityMeters)}")
                    }
                    views.setTextViewText(R.id.tv_weather_status, detailParts.joinToString("  ·  "))

                    // زمان به‌روزرسانی
                    val requestedAt = IrimoWeatherData.requestTime(context)
                    val sourceTime = irimo.updateTime.ifBlank { "—" }
                    val metaText = if (requestedAt.isNotBlank()) {
                        "${pd(sourceTime)}  ·  ${pd(requestedAt)}"
                    } else {
                        pd(sourceTime)
                    }
                    views.setTextViewText(R.id.tv_meta, metaText)
                } else {
                    views.setTextViewText(R.id.tv_condition, "—")
                    views.setTextViewText(R.id.tv_weather_status, "")
                    views.setTextViewText(R.id.tv_meta, "")
                }

                // Dates – فشرده برای ۲×۲
                val weekday = SolarCalculator.weekdayFa(dayOfWeek)
                val jalaliText = SolarCalculator.formatJalaliFull(year, month, day)
                val gregorianText = SolarCalculator.formatGregorianFa(year, month, day)
                val jalaliShort = jalaliText.substringBeforeLast(" ")
                val gregorianShort = gregorianText.substringBeforeLast(" ")
                val datesText = buildString {
                    append(weekday)
                    if (showJalali || showGregorian) append(" · ")
                    when {
                        showJalali && showGregorian -> append("$jalaliShort · $gregorianShort")
                        showJalali -> append(jalaliShort)
                        showGregorian -> append(gregorianShort)
                    }
                }
                views.setTextViewText(R.id.tv_dates, datesText)

                // Solar
                if (showSolar) {
                    val today = SolarCalculator.solarDay(year, dayOfYear, lat, lon)
                    val sunrise = pd(SolarCalculator.formatTime(today.sunrise, use24h))
                    val sunset = pd(SolarCalculator.formatTime(today.sunset, use24h))
                    views.setTextViewText(R.id.tv_solar, "$sunrise  ↗  $sunset")
                    views.setViewVisibility(R.id.tv_solar, View.VISIBLE)
                } else {
                    views.setViewVisibility(R.id.tv_solar, View.GONE)
                }

            } catch (e: Exception) {
                Log.e(TAG, "update content", e)
                views.setTextViewText(R.id.tv_time, "--:--")
                views.setTextViewText(R.id.tv_condition, "خطا")
                views.setTextViewText(R.id.tv_weather_status, "")
                views.setTextViewText(R.id.tv_meta, "")
                views.setTextViewText(R.id.tv_dates, "")
                views.setTextViewText(R.id.tv_solar, "")
            }

            try {
                // ساعت → یادداشت‌ها
                val notesIntent = Intent(context, NotesActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                val notesPi = PendingIntent.getActivity(
                    context, 2005, notesIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )

                // بخش هوا → رفرش + باز کردن صفحه IRIMO
                val weatherClickIntent = Intent(context, ClockWidgetProvider::class.java).apply {
                    action = ACTION_WEATHER_CLICK
                }
                val weatherClickPi = PendingIntent.getBroadcast(
                    context, 2004, weatherClickIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )

                // تاریخ و طلوع/غروب → تنظیمات
                val settingsIntent = Intent(context, SettingsActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                val settingsPi = PendingIntent.getActivity(
                    context, 2002, settingsIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )

                // ساعت → Notes
                views.setOnClickPendingIntent(R.id.tv_time, notesPi)

                // بخش هوا (شامل meta) → رفرش + لینک
                views.setOnClickPendingIntent(R.id.tv_condition, weatherClickPi)
                views.setOnClickPendingIntent(R.id.tv_weather_status, weatherClickPi)
                views.setOnClickPendingIntent(R.id.tv_meta, weatherClickPi)

                // تاریخ و خورشید → Settings
                views.setOnClickPendingIntent(R.id.tv_dates, settingsPi)
                views.setOnClickPendingIntent(R.id.tv_solar, settingsPi)

                // کلیک روی پنل کلی (فضای خالی) هم تنظیمات باز کند
                views.setOnClickPendingIntent(R.id.clock_panel, settingsPi)

            } catch (_: Exception) {}

            try {
                manager.updateAppWidget(ids, views)
            } catch (e: Exception) {
                Log.e(TAG, "updateAppWidget", e)
            }
        }

        private fun pendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, ClockWidgetProvider::class.java).setAction(ACTION_TICK)
            return PendingIntent.getBroadcast(
                context, 1001, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun schedule(context: Context) {
            try {
                val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val pi = pendingIntent(context)
                val cal = Calendar.getInstance()
                cal.add(Calendar.MINUTE, 1)
                cal.set(Calendar.SECOND, 0)
                cal.set(Calendar.MILLISECOND, 0)
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC, cal.timeInMillis, pi)
                } else {
                    am.setExact(AlarmManager.RTC, cal.timeInMillis, pi)
                }
            } catch (_: Exception) {}
        }
    }

    // Handle weather area click: refresh data then open IRIMO page
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_WEATHER_CLICK) {
            try {
                IrimoWeatherData.refreshIfNeeded(context, force = true)
            } catch (_: Exception) {}
            // Open IRIMO page
            try {
                val weatherIntent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://www.irimo.ir/far/wd/701-%D9%88%D8%B6%D8%B9-%D9%87%D9%88%D8%A7%DB%8C-%D8%AA%D9%87%D8%B1%D8%A7%D9%86.html?id=17561")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(weatherIntent)
            } catch (_: Exception) {}
            refreshAll(context)
            return
        }
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_REFRESH -> {
                try {
                    IrimoWeatherData.refreshIfNeeded(context, force = true)
                } catch (_: Exception) {}
                refreshAll(context)
            }
            ACTION_TICK,
            Intent.ACTION_USER_PRESENT,
            Intent.ACTION_SCREEN_ON,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_BOOT_COMPLETED -> refreshAll(context)
        }
    }
}
