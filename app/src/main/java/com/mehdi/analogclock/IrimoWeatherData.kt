package com.mehdi.analogclock

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object IrimoWeatherData {
    data class Snapshot(
        val temperature: Int,
        val minimum: Int,
        val maximum: Int,
        val visibilityMeters: Int,
        val windKilometersPerHour: Int,
        val weatherCondition: String,
        val windCondition: String,
        val updateTime: String,
        val temperatureDiagnostics: String
    )

    private const val PREFS = "clock_widget_prefs"
    private const val HOME = "https://www.irimo.ir/far/index.php"
    private const val TEHRAN = "https://www.irimo.ir/far/wd/701-%D9%88%D8%B6%D8%B9-%D9%87%D9%88%D8%A7%DB%8C-%D8%AA%D9%87%D8%B1%D8%A7%D9%86.html?id=17561"
    private const val KEY_FETCHED = "irimo_fetched_at"
    private const val KEY_REQUESTED = "irimo_requested_at"
    private val pool = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val fetching = AtomicBoolean(false)

    fun requestTime(context: Context): String {
        val timestamp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(KEY_REQUESTED, 0L)
        if (timestamp <= 0L) return ""
        val calendar = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Asia/Tehran"))
        calendar.timeInMillis = timestamp
        return "%02d:%02d".format(calendar.get(java.util.Calendar.HOUR_OF_DAY), calendar.get(java.util.Calendar.MINUTE))
    }

    fun read(context: Context): Snapshot? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val temperature = p.getInt("irimo_temperature", Int.MIN_VALUE)
        if (temperature == Int.MIN_VALUE) return null
        return Snapshot(
            temperature = temperature,
            minimum = p.getInt("irimo_minimum", -1),
            maximum = p.getInt("irimo_maximum", -1),
            visibilityMeters = p.getInt("irimo_visibility", -1),
            windKilometersPerHour = p.getInt("irimo_wind", -1),
            weatherCondition = p.getString("irimo_weather_condition", "").orEmpty(),
            windCondition = p.getString("irimo_wind_condition", "").orEmpty(),
            updateTime = p.getString("irimo_update_time", "").orEmpty(),
            temperatureDiagnostics = p.getString("irimo_temperature_diagnostics", "").orEmpty()
        )
    }

    fun refreshIfNeeded(
        context: Context,
        force: Boolean = false,
        onComplete: ((String) -> Unit)? = null
    ) {
        val app = context.applicationContext
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val interval = p.getInt("irimo_refresh_min", 15).coerceIn(5, 120) * 60_000L
        if (!force && now - p.getLong(KEY_FETCHED, 0L) < interval) {
            onComplete?.let { callback ->
                main.post { callback(p.getString("irimo_last_status", "اطلاعات قبلی هنوز معتبر است").orEmpty()) }
            }
            return
        }
        if (!fetching.compareAndSet(false, true)) {
            onComplete?.let { callback -> main.post { callback("درخواست قبلی هنوز در حال اجراست؛ چند ثانیه بعد دوباره بزنید.") } }
            return
        }

        // Save the time this refresh request is initiated, using Tehran local time when displayed.
        p.edit().putLong(KEY_REQUESTED, now).apply()

        // Always use Tehran; ignore any station selection saved by older versions.
        p.edit().remove("irimo_station_url").remove("irimo_station_name").apply()
        val stationUrl = TEHRAN
        Thread {
            var resultMessage: String
            try {
                val html = get(stationUrl)
                val snapshot = parseStation(html)
                if (snapshot != null) {
                    p.edit()
                        .putInt("irimo_temperature", snapshot.temperature)
                        .putInt("irimo_minimum", snapshot.minimum)
                        .putInt("irimo_maximum", snapshot.maximum)
                        .putInt("irimo_visibility", snapshot.visibilityMeters)
                        .putInt("irimo_wind", snapshot.windKilometersPerHour)
                        .putString("irimo_weather_condition", snapshot.weatherCondition)
                        .putString("irimo_wind_condition", snapshot.windCondition)
                        .putString("irimo_update_time", snapshot.updateTime)
                        .putString("irimo_temperature_diagnostics", snapshot.temperatureDiagnostics)
                        .putLong(KEY_FETCHED, System.currentTimeMillis())
                        .apply()
                    val windText = when {
                        snapshot.windCondition.isNotBlank() -> snapshot.windCondition
                        snapshot.windKilometersPerHour >= 0 -> "${snapshot.windKilometersPerHour} کیلومتر/ساعت"
                        else -> "پیدا نشد"
                    }
                    resultMessage = "دریافت موفق از تهران: دما ${snapshot.temperature}°، کمینه ${snapshot.minimum}°، بیشینه ${snapshot.maximum}°، دید ${snapshot.visibilityMeters} متر، وضعیت هوا ${snapshot.weatherCondition.ifBlank { "پیدا نشد" }}، باد $windText؛ ساعت منبع ${snapshot.updateTime.ifBlank { "در صفحه پیدا نشد" }}. جزئیات کمینه/بیشینه: ${snapshot.temperatureDiagnostics.ifBlank { "موردی پیدا نشد" }}"
                    main.post {
                        val manager = AppWidgetManager.getInstance(app)
                        val ids = manager.getAppWidgetIds(
                            ComponentName(app, ClockWidgetProvider::class.java)
                        )
                        if (ids.isNotEmpty()) ClockWidgetProvider.update(app, manager, ids)
                    }
                } else {
                    val visible = clean(html)
                    val title = Regex("(?is)<title[^>]*>(.*?)</title>").find(html)
                        ?.groupValues?.get(1)?.let { clean(it) }?.take(100).orEmpty()
                    val found = listOf("هوای حاضر", "دمای فعلی", "دمای کنونی", "دید افقی", "سرعت باد", "آخرین بروز رسانی")
                        .filter { visible.contains(it, true) }
                    val labelAt = visible.indexOf("هوای حاضر", ignoreCase = true)
                    val tempContext = if (labelAt >= 0) visible.substring(maxOf(0, labelAt - 100), minOf(visible.length, labelAt + 220)) else "عبارت هوای حاضر در متن پاک‌سازی‌شده پیدا نشد"
                    val diagnosticCells = Regex("(?is)<t[dh]\\b[^>]*>(.*?)</t[dh]>")
                        .findAll(html)
                        .map { clean(it.groupValues[1]).replace(Regex("\\s+"), " ").trim() }
                        .filter { it.isNotBlank() }
                        .toList()
                    val temperatureCells = diagnosticCells.withIndex()
                        .filter { it.value.contains("هوای حاضر", true) || it.value.contains("دما", true) || it.value.contains("تهران", true) }
                        .take(8)
                        .joinToString(" || ") { "[${it.index}] ${it.value.take(100)}" }
                    resultMessage = "اتصال به IRIMO برقرار شد (HTTP 200، ${html.length} نویسه)، اما دمای فعلی استخراج نشد. عنوان صفحه: ${title.ifBlank { "ندارد" }}. عبارت‌های پیدا شده: ${found.joinToString("، ").ifBlank { "هیچ‌کدام" }}. متن اطراف هوای حاضر: $tempContext. سلول‌های مرتبط: ${temperatureCells.ifBlank { "سلول جدولی مرتبط ندارد" }}"
                    p.edit().putLong(KEY_FETCHED, System.currentTimeMillis() - interval + 60_000L).apply()
                }
            } catch (e: Exception) {
                resultMessage = "خطای دریافت IRIMO: ${e.javaClass.simpleName}: ${e.message ?: "بدون توضیح"}"
                p.edit().putLong(KEY_FETCHED, System.currentTimeMillis() - interval + 60_000L).apply()
            } finally {
                fetching.set(false)
            }
            p.edit().putString("irimo_last_status", resultMessage).apply()
            onComplete?.let { callback -> main.post { callback(resultMessage) } }
        }.apply {
            name = "IRIMOWeatherFetch"
            isDaemon = true
            start()
        }
    }

    private fun parseStation(html: String): Snapshot? {
        // IRIMO pages contain nested tables and inconsistent label/value cell layouts.
        // Read both individual table cells and the complete visible text.
        val cells = Regex("(?is)<t[dh]\\b[^>]*>(.*?)</t[dh]>")
            .findAll(html)
            .map { clean(it.groupValues[1]).replace(Regex("\\s+"), " ").trim() }
            .filter { it.isNotBlank() }
            .toList()
        val text = clean(html).replace('\u200c', ' ').replace(Regex("\\s+"), " ").trim()

        fun digits(value: String): String = persianToEnglish(value)

        fun numberIn(value: String?): Int {
            if (value.isNullOrBlank()) return -1
            val match = Regex("-?\\d+(?:[.,]\\d+)?").find(digits(value)) ?: return -1
            return match.value.replace(",", ".").toDoubleOrNull()?.toInt() ?: -1
        }

        fun valueFor(vararg labels: String): String? {
            for (i in cells.indices) {
                val cell = cells[i]
                val label = labels.firstOrNull { cell.contains(it, true) } ?: continue
                val after = cell.substringAfter(label, "").trim().trim(':', '：', '-', ' ')
                if (numberIn(after) >= 0) return after
                for (j in i + 1 until minOf(i + 4, cells.size)) {
                    if (numberIn(cells[j]) >= 0) return cells[j]
                }
            }
            for (label in labels.sortedByDescending { it.length }) {
                val pattern = Regex(
                    "(?is)" + Regex.escape(label) + "\\s*[:：]?\\s*([^،؛|]{0,35}?[0-9۰-۹٠-٩][0-9۰-۹٠-٩.,]*)"
                )
                val match = pattern.find(text)
                if (match != null) return match.groupValues[1]
            }
            return null
        }

        // Current temperature is shown beside the Tehran city name, before the "هوای حاضر" heading.
        // Example from the live page: "تهران | 18° c".
        // The live Tehran temperature is plain page text, not a table cell:
        // "تهران 13° c" and appears before the "هوای حاضر" heading.
        val tehranTemperature = Regex("تهران\\s*(?:\\|\\s*)?([0-9۰-۹٠-٩]{1,2})\\s*°", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.get(1)?.let { numberIn(it) } ?: -1
        val temp = if (tehranTemperature >= 0) tehranTemperature
            else numberIn(valueFor("دمای فعلی", "دمای کنونی", "درجه حرارت"))
        if (temp == -1) return null

        // Extract only a temperature followed by the degree sign. This avoids
        // mistaking the "24" in "24 hours" for a temperature value.
        fun temperatureAfterLabel(vararg labels: String): Int {
            val degreePattern = Regex("(-?[0-9۰-۹٠-٩]{1,2})\\s*°")
            for (i in cells.indices) {
                val cell = cells[i]
                val label = labels.sortedByDescending { it.length }
                    .firstOrNull { cell.contains(it, true) } ?: continue
                degreePattern.find(cell.substringAfter(label, ""))?.groupValues?.get(1)?.let {
                    return numberIn(it)
                }
                for (j in i + 1 until minOf(i + 4, cells.size)) {
                    degreePattern.find(cells[j])?.groupValues?.get(1)?.let {
                        return numberIn(it)
                    }
                }
            }
            for (label in labels.sortedByDescending { it.length }) {
                val pattern = Regex(
                    "(?is)" + Regex.escape(label) + ".{0,140}?(-?[0-9۰-۹٠-٩]{1,2})\\s*°"
                )
                pattern.find(text)?.groupValues?.get(1)?.let { return numberIn(it) }
            }
            return -1
        }

        val min = temperatureAfterLabel("کمینه دما", "حداقل دما", "دمای کمینه")
        val max = temperatureAfterLabel("بیشینه دما", "حداکثر دما", "دمای بیشینه")

        val temperatureDiagnostics = cells.withIndex()
            .filter { it.value.contains("کمینه", true) || it.value.contains("بیشینه", true) }
            .take(6)
            .joinToString(" || ") { indexed ->
                val nearby = cells.drop(indexed.index).take(3).joinToString(" / ")
                "[${indexed.index}] ${nearby.take(130)}"
            }.ifBlank {
                val snippets = listOf("کمینه", "بیشینه").mapNotNull { label ->
                    val at = text.indexOf(label, ignoreCase = true)
                    if (at < 0) null else text.substring(maxOf(0, at - 35), minOf(text.length, at + 150))
                }
                snippets.joinToString(" || ").ifBlank { "برچسب کمینه/بیشینه در متن نیست" }
            }

        // IRIMO sometimes puts the value and its unit in separate table cells.
        // Collect the visibility label and its following cells together before parsing.
        val visibilityLabelIndex = cells.indexOfFirst {
            it.contains("دید افقی", true) || it.contains("عمق دید", true)
        }
        val visibilityRaw = if (visibilityLabelIndex >= 0) {
            cells.drop(visibilityLabelIndex).take(4).joinToString(" ")
        } else {
            valueFor("دید افقی", "عمق دید").orEmpty()
        }
        val visibilityValue = Regex("-?\\d+(?:[.,]\\d+)?")
            .find(persianToEnglish(visibilityRaw))
            ?.value
            ?.replace(",", ".")
            ?.toDoubleOrNull()
        val visibility = when {
            visibilityValue == null -> -1
            visibilityRaw.contains("کیلومتر", true) ||
                Regex("\\bkm\\b", RegexOption.IGNORE_CASE).containsMatchIn(visibilityRaw) ->
                kotlin.math.round(visibilityValue * 1000.0).toInt()
            visibilityRaw.contains("متر", true) ||
                Regex("\\bm\\b", RegexOption.IGNORE_CASE).containsMatchIn(visibilityRaw) ->
                kotlin.math.round(visibilityValue).toInt()
            else -> numberIn(visibilityRaw)
        }

        // Extract the current descriptive conditions next to the IRIMO observation labels.
        // Search only a short window after each label so forecast descriptions are not reused.
        fun descriptorAfter(labels: List<String>, terms: List<String>, radius: Int): String {
            for (label in labels) {
                val at = text.indexOf(label, ignoreCase = true)
                if (at < 0) continue
                val section = text.substring(at + label.length, minOf(text.length, at + label.length + radius))
                val match = terms.sortedByDescending { it.length }
                    .firstOrNull { term -> section.contains(term, ignoreCase = true) }
                if (match != null) return match
            }
            return ""
        }

        val weatherCondition = descriptorAfter(
            listOf("هوای حاضر", "وضعیت هوا"),
            listOf("غبار محلی", "تمام ابری", "نیمه ابری", "کمی ابری", "صاف", "ابری", "غبارآلود", "مه آلود", "مه", "بارانی", "بارش باران", "برفی", "رگبار", "طوفانی", "گرد و خاک"),
            180
        )
        val windCondition = descriptorAfter(
            listOf("سرعت باد", "وضعیت باد"),
            listOf("آرام", "سکون", "ملایم", "ضعیف", "متوسط", "شدید"),
            100
        )

        // Never take an unqualified number for wind: the next number in the page
        // can belong to visibility (for example 7000 metres).
        // Prefer the explicitly labelled km/h value near the wind label.
        val windSection = text.substringAfter("سرعت باد", "").take(180)
        val windKmhMatch = Regex("([0-9۰-۹٠-٩]{1,3})\\s*کیلومتر\\s*بر\\s*ساعت")
            .find(windSection)
        val windMsMatch = Regex("([0-9۰-۹٠-٩]{1,2})\\s*متر\\s*بر\\s*ثانیه")
            .find(windSection)
        val wind = windKmhMatch?.groupValues?.get(1)?.let { numberIn(it) }
            ?: windMsMatch?.groupValues?.get(1)?.let { numberIn(it) }
                ?.let { kotlin.math.round(it * 3.6).toInt() }
            ?: -1

        val updateMatch = Regex(
            "(?is)(?:آخرین\\s*بروز\\s*رسانی|آخرین\\s*بروزرسانی|آخرین\\s*به\\s*روز\\s*رسانی|زمان\\s*به\\s*روزرسانی).{0,80}?([0-9۰-۹٠-٩]{1,2}\\s*:\\s*[0-9۰-۹٠-٩]{2})"
        ).find(text)
        val time = updateMatch?.groupValues?.get(1)
            ?.let { digits(it).replace(" ", "") }.orEmpty()

        return Snapshot(temp, min, max, visibility, wind, weatherCondition, windCondition, time, temperatureDiagnostics)
    }

    private fun get(url: String): String {
        var connection: HttpURLConnection? = null
        try {
            connection = URL(url).openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.connectTimeout = 18000
            connection.readTimeout = 22000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36"
            )
            connection.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8")
            connection.setRequestProperty("Accept-Language", "fa-IR,fa;q=0.9,en;q=0.8")
            connection.setRequestProperty("Referer", HOME)
            connection.setRequestProperty("Cache-Control", "no-cache")
            val code = connection.responseCode
            if (code !in 200..299) error("HTTP $code")
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().take(2_000_000) }
        } finally {
            connection?.disconnect()
        }
    }

    private fun clean(html: String): String =
        html.replace(Regex("(?is)<script[^>]*>.*?</script>|<style[^>]*>.*?</style>"), " ")
            .replace(Regex("(?i)<br\\s*/?>|</(td|th|tr|li|p|div|h[1-6])\\s*>"), "\n")
            .replace(Regex("<[^>]+>"), " ")
            .replace("&nbsp;", " ")
            .replace("&zwnj;", "‌")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace(Regex("[\\t ]+"), " ")
            .replace(Regex(" *\\n *"), "\n")
            .trim()

    private fun persianToEnglish(value: String): String {
        val out = StringBuilder(value.length)
        value.forEach { ch ->
            val converted = when (ch) {
                in '۰'..'۹' -> ('0'.code + (ch.code - '۰'.code)).toChar()
                in '٠'..'٩' -> ('0'.code + (ch.code - '٠'.code)).toChar()
                else -> ch
            }
            out.append(converted)
        }
        return out.toString()
    }

    private fun absolute(href: String): String = when {
        href.startsWith("http") -> href
        href.startsWith("//") -> "https:$href"
        href.startsWith("/") -> "https://www.irimo.ir$href"
        else -> "https://www.irimo.ir/far/$href"
    }
}
