package com.miloco.core.harness

import com.miloco.core.domain.EgressPolicy
import com.miloco.core.domain.HouseholdProfile
import com.miloco.core.domain.HouseholdWeatherSnapshot
import com.miloco.core.domain.WeatherDailyForecast
import com.miloco.core.domain.WeatherHourlyForecast
import com.miloco.core.storage.MilocoStore
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.hypot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

data class ResolvedGeoLocation(
    val city: String,
    val district: String = "",
    val latitude: Double,
    val longitude: Double,
    val timezone: String = "Asia/Shanghai",
) {
    fun displayLabel(): String = listOf(city.trim(), district.trim())
        .filter { it.isNotEmpty() }
        .distinct()
        .joinToString("·")
}

/**
 * Pure-JVM household location geocoder & 5-day weather + AQI fetcher powered by Open-Meteo
 * (zero API key required, sub-second response, 30-minute SQLite cache, built-in major Chinese
 * city/district coordinate fallback, and strict `EgressPolicy.zeroEgress` compliance).
 */
class WeatherService(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build(),
    private val httpGetOverride: (suspend (url: String) -> String)? = null,
) {
    private val parser = Json { ignoreUnknownKeys = true }

    suspend fun resolveLocation(
        rawQuery: String,
        allowRemoteLookup: Boolean = true,
    ): ResolvedGeoLocation? {
        val clean = rawQuery.trim()
        if (clean.isEmpty()) return null

        // Check fast built-in Chinese city/district dictionary first (0ms offline-friendly match!)
        findBuiltInChinaCity(clean)?.let { return it }
        if (!allowRemoteLookup) return null

        // Fallback to Open-Meteo geocoding (try exact query, then normalized city token without 市/区/县)
        val candidates = buildList {
            add(clean)
            val stripped = clean.replace(Regex("[省市区县·,\\s]+"), " ").trim()
            if (stripped.isNotEmpty() && stripped != clean) add(stripped)
            stripped.split(" ").firstOrNull()?.takeIf { it.isNotBlank() && it != clean && it != stripped }?.let { add(it) }
        }
        for (q in candidates) {
            val encoded = URLEncoder.encode(q, StandardCharsets.UTF_8.name())
            val url = "https://geocoding-api.open-meteo.com/v1/search?name=$encoded&count=3&language=zh&format=json"
            val body = runCatching { httpGet(url) }.getOrNull() ?: continue
            val results = runCatching { parser.parseToJsonElement(body).jsonObject["results"]?.jsonArray }.getOrNull()
                ?: continue
            val hit = results.firstOrNull()?.jsonObject ?: continue
            val lat = hit["latitude"]?.jsonPrimitive?.doubleOrNull ?: continue
            val lon = hit["longitude"]?.jsonPrimitive?.doubleOrNull ?: continue
            val name = hit["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifEmpty { q }
            val admin1 = hit["admin1"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val tz = hit["timezone"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifEmpty { "Asia/Shanghai" }
            val (city, district) = if (admin1.isNotEmpty() && admin1 != name && !name.contains(admin1.removeSuffix("市"))) {
                admin1.removeSuffix("市") to name
            } else {
                name to ""
            }
            return ResolvedGeoLocation(
                city = city,
                district = district,
                latitude = lat,
                longitude = lon,
                timezone = tz,
            )
        }
        return null
    }

    suspend fun fetchWeather(
        latitude: Double,
        longitude: Double,
        locationLabel: String,
        timezone: String = "Asia/Shanghai",
        forecastDays: Int = 14,
        nowMs: Long = System.currentTimeMillis(),
    ): HouseholdWeatherSnapshot = coroutineScope {
        val latStr = String.format(Locale.US, "%.4f", latitude)
        val lonStr = String.format(Locale.US, "%.4f", longitude)
        val days = forecastDays.coerceIn(1, 16)
        val forecastUrl = "https://api.open-meteo.com/v1/forecast" +
            "?latitude=$latStr&longitude=$lonStr" +
            "&current=temperature_2m,relative_humidity_2m,apparent_temperature,weather_code,wind_speed_10m" +
            "&hourly=temperature_2m,precipitation_probability,weather_code" +
            "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
            "&timezone=auto&forecast_days=$days"
        val aqiUrl = "https://air-quality-api.open-meteo.com/v1/air-quality" +
            "?latitude=$latStr&longitude=$lonStr&current=pm2_5,us_aqi&timezone=auto"

        val forecastDeferred = async { httpGet(forecastUrl) }
        val aqiDeferred = async { runCatching { httpGet(aqiUrl) }.getOrNull() }

        val forecastRoot = parser.parseToJsonElement(forecastDeferred.await()).jsonObject
        val currentObj = forecastRoot["current"]?.jsonObject
            ?: error("天气接口返回缺少 current 字段")
        val resolvedTz = forecastRoot["timezone"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: timezone

        val curTimeStr = currentObj["time"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val curTemp = currentObj["temperature_2m"]?.jsonPrimitive?.doubleOrNull
            ?: error("天气接口返回缺少 temperature_2m")
        val curApparent = currentObj["apparent_temperature"]?.jsonPrimitive?.doubleOrNull
        val curHumidity = currentObj["relative_humidity_2m"]?.jsonPrimitive?.intOrNull
        val curWind = currentObj["wind_speed_10m"]?.jsonPrimitive?.doubleOrNull
        val curCode = currentObj["weather_code"]?.jsonPrimitive?.intOrNull ?: 0

        val hourlyObj = forecastRoot["hourly"]?.jsonObject
        val hTimes = hourlyObj?.get("time")?.jsonArray.orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }
        val hTemps = hourlyObj?.get("temperature_2m")?.jsonArray.orEmpty().map { it.jsonPrimitive.doubleOrNull ?: curTemp }
        val hCodes = hourlyObj?.get("weather_code")?.jsonArray.orEmpty().map { it.jsonPrimitive.intOrNull ?: 0 }
        val hProbs = hourlyObj?.get("precipitation_probability")?.jsonArray.orEmpty().map { it.jsonPrimitive.intOrNull }
        val curHourPrefix = if (curTimeStr.length >= 13) curTimeStr.substring(0, 13) + ":00" else ""
        val startHourIdx = if (curHourPrefix.isNotEmpty()) {
            hTimes.indexOfFirst { it >= curHourPrefix }.takeIf { it >= 0 } ?: 0
        } else {
            0
        }
        val hourlyList = (startHourIdx until minOf(hTimes.size, startHourIdx + 48)).map { idx ->
            val code = hCodes.getOrElse(idx) { 0 }
            WeatherHourlyForecast(
                time = hTimes[idx],
                weatherCode = code,
                conditionLabel = wmoCodeToChinese(code),
                tempC = hTemps.getOrElse(idx) { curTemp },
                precipProbPct = hProbs.getOrNull(idx),
            )
        }

        val dailyObj = forecastRoot["daily"]?.jsonObject
        val dates = dailyObj?.get("time")?.jsonArray.orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }
        val codes = dailyObj?.get("weather_code")?.jsonArray.orEmpty().map { it.jsonPrimitive.intOrNull ?: 0 }
        val maxes = dailyObj?.get("temperature_2m_max")?.jsonArray.orEmpty().map { it.jsonPrimitive.doubleOrNull ?: curTemp }
        val mins = dailyObj?.get("temperature_2m_min")?.jsonArray.orEmpty().map { it.jsonPrimitive.doubleOrNull ?: curTemp }
        val probs = dailyObj?.get("precipitation_probability_max")?.jsonArray.orEmpty().map { it.jsonPrimitive.intOrNull }

        val dailyList = dates.indices.map { idx ->
            val code = codes.getOrElse(idx) { 0 }
            WeatherDailyForecast(
                date = dates[idx],
                weatherCode = code,
                conditionLabel = wmoCodeToChinese(code),
                tempMinC = mins.getOrElse(idx) { curTemp },
                tempMaxC = maxes.getOrElse(idx) { curTemp },
                precipProbPct = probs.getOrNull(idx),
            )
        }

        val aqiCurrent = aqiDeferred.await()?.let { raw ->
            runCatching { parser.parseToJsonElement(raw).jsonObject["current"]?.jsonObject }.getOrNull()
        }
        val pm25 = aqiCurrent?.get("pm2_5")?.jsonPrimitive?.doubleOrNull
        val usAqi = aqiCurrent?.get("us_aqi")?.jsonPrimitive?.intOrNull

        HouseholdWeatherSnapshot(
            locationLabel = locationLabel.ifBlank { "$latStr,$lonStr" },
            latitude = latitude,
            longitude = longitude,
            timezone = resolvedTz,
            fetchedAtMs = nowMs,
            currentTempC = curTemp,
            apparentTempC = curApparent,
            currentHumidityPct = curHumidity,
            currentWindKmh = curWind,
            currentWeatherCode = curCode,
            currentConditionLabel = wmoCodeToChinese(curCode),
            currentPm25 = pm25,
            currentUsAqi = usAqi,
            hourlyForecasts = hourlyList,
            dailyForecasts = dailyList,
        )
    }

    /**
     * Automatically seeds or updates the household's location & weather from Mi Home `/homeroom/gethome`
     * coordinates (`latitude`, `longitude`, `address`), unless the user has explicitly locked a manual override.
     * Strictly truncates any street/building address to city/district level before persistence!
     */
    suspend fun syncHomeLocationFromMiot(
        store: MilocoStore,
        homeName: String,
        latitude: Double?,
        longitude: Double?,
        rawAddress: String = "",
        egressPolicy: EgressPolicy = EgressPolicy(),
        nowMs: Long = System.currentTimeMillis(),
    ): HouseholdWeatherSnapshot? {
        if (latitude == null || longitude == null) return null
        if (abs(latitude) < 0.001 && abs(longitude) < 0.001) return null
        val current = runCatching { store.getKv<HouseholdProfile>(ButlerHarness.KV_HOUSEHOLD_PROFILE) }.getOrNull()
            ?: HouseholdProfile()
        if (current.locationSource == "manual" && current.hasLocationConfigured()) {
            return getOrRefreshHomeWeather(store, current, egressPolicy, forceRefresh = false, nowMs = nowMs)
        }
        val (city, district) = inferCityAndDistrictSafely(rawAddress, latitude, longitude, fallbackName = homeName)
        val curLat = current.locationLatitude
        val curLon = current.locationLongitude
        val geoChanged = curLat == null ||
            curLon == null ||
            abs(curLat - latitude) > 0.02 ||
            abs(curLon - longitude) > 0.02 ||
            current.locationCity != city
        val nextProfile = if (geoChanged || current.locationSource.isBlank()) {
            current.copy(
                locationCity = city,
                locationDistrict = district,
                locationLatitude = latitude,
                locationLongitude = longitude,
                locationTimezone = current.locationTimezone.ifBlank { "Asia/Shanghai" },
                locationSource = "miot_home",
            ).also {
                runCatching { store.setKv(ButlerHarness.KV_HOUSEHOLD_PROFILE, it) }
                if (geoChanged) runCatching { store.deleteKv(KV_HOUSEHOLD_WEATHER) }
            }
        } else {
            current
        }
        return getOrRefreshHomeWeather(
            store = store,
            profile = nextProfile,
            egressPolicy = egressPolicy,
            forceRefresh = geoChanged,
            nowMs = nowMs,
        )
    }

    /**
     * Reads cached household weather from SQLite (`household_weather_cache_v1`), refreshing silently
     * via Open-Meteo whenever stale (> 30 min) or `forceRefresh == true`. Respects `zeroEgress`.
     */
    suspend fun getOrRefreshHomeWeather(
        store: MilocoStore,
        profile: HouseholdProfile?,
        egressPolicy: EgressPolicy = EgressPolicy(),
        forceRefresh: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): HouseholdWeatherSnapshot? {
        val cached = runCatching { store.getKv<HouseholdWeatherSnapshot>(KV_HOUSEHOLD_WEATHER) }.getOrNull()
        if (profile == null || !profile.hasLocationConfigured()) {
            return null
        }
        val matchingCached = cached?.takeIf { matchesProfileLocation(it, profile) }
        val targetLat = profile.locationLatitude
        val targetLon = profile.locationLongitude
        val cacheFresh = matchingCached != null && (nowMs - matchingCached.fetchedAtMs) in 0L..WEATHER_CACHE_TTL_MS
        if (!forceRefresh && cacheFresh) {
            return matchingCached
        }
        if (!egressPolicy.canUsePublicReadOnlyTools) {
            return matchingCached
        }

        val resolvedLat: Double
        val resolvedLon: Double
        val resolvedLabel: String
        val resolvedTz: String
        if (targetLat != null && targetLon != null) {
            resolvedLat = targetLat
            resolvedLon = targetLon
            resolvedLabel = profile.formattedLocationLabel().ifEmpty { "${"%.2f".format(targetLat)},${"%.2f".format(targetLon)}" }
            resolvedTz = profile.locationTimezone.ifBlank { "Asia/Shanghai" }
        } else {
            val query = listOf(profile.locationCity, profile.locationDistrict).filter { it.isNotBlank() }.joinToString(" ")
            val geo = resolveLocation(query, allowRemoteLookup = true) ?: return matchingCached
            resolvedLat = geo.latitude
            resolvedLon = geo.longitude
            resolvedLabel = profile.formattedLocationLabel().ifEmpty { geo.displayLabel() }
            resolvedTz = geo.timezone
            // Re-read the latest HouseholdProfile before saving geocoded coordinates and merge ONLY location fields
            // (conditional on the city/district query still matching) so a concurrent profile edit is never clobbered!
            runCatching {
                val latestProfile = store.getKv<HouseholdProfile>(ButlerHarness.KV_HOUSEHOLD_PROFILE) ?: profile
                val latestQuery = listOf(latestProfile.locationCity, latestProfile.locationDistrict)
                    .filter { it.isNotBlank() }
                    .joinToString(" ")
                if (latestQuery == query && latestProfile.locationLatitude == null && latestProfile.locationLongitude == null) {
                    store.setKv(
                        ButlerHarness.KV_HOUSEHOLD_PROFILE,
                        latestProfile.copy(
                            locationLatitude = resolvedLat,
                            locationLongitude = resolvedLon,
                            locationTimezone = resolvedTz,
                        ),
                    )
                }
            }
        }

        return runCatching {
            fetchWeather(
                latitude = resolvedLat,
                longitude = resolvedLon,
                locationLabel = resolvedLabel,
                timezone = resolvedTz,
                nowMs = nowMs,
            ).also { fresh ->
                runCatching { store.setKv(KV_HOUSEHOLD_WEATHER, fresh) }
            }
        }.getOrElse { matchingCached }
    }

    private suspend fun httpGet(url: String): String {
        httpGetOverride?.let { return it(url) }
        var lastError: Throwable? = null
        for (attempt in 0..1) {
            try {
                return withContext(Dispatchers.IO) {
                    val req = Request.Builder()
                        .url(url)
                        .header("User-Agent", "MilocoHomeButler/3.7")
                        .get()
                        .build()
                    httpClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) error("HTTP ${resp.code} from weather service")
                        resp.body?.string().orEmpty()
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                lastError = t
                if (attempt == 0) delay(350L)
            }
        }
        throw lastError ?: IllegalStateException("Weather HTTP fetch failed")
    }

    companion object {
        const val KV_HOUSEHOLD_WEATHER: String = "household_weather_cache_v1"
        const val WEATHER_CACHE_TTL_MS: Long = 30L * 60_000L

        fun wmoCodeToChinese(code: Int): String = when (code) {
            0 -> "晴朗"
            1 -> "大部晴朗"
            2 -> "多云"
            3 -> "阴"
            45, 48 -> "雾"
            51, 53, 55 -> "毛毛雨"
            56, 57 -> "冻毛毛雨"
            61 -> "小雨"
            63 -> "中雨"
            65 -> "大雨"
            66, 67 -> "冻雨"
            71 -> "小雪"
            73 -> "中雪"
            75 -> "大雪"
            77 -> "霰/雪粒"
            80 -> "小阵雨"
            81 -> "中阵雨"
            82 -> "强阵雨"
            85, 86 -> "阵雪"
            95 -> "雷阵雨"
            96, 99 -> "雷阵雨伴冰雹"
            else -> "多云"
        }

        fun matchesProfileLocation(
            cached: HouseholdWeatherSnapshot?,
            profile: HouseholdProfile?,
        ): Boolean {
            if (cached == null || profile == null || !profile.hasLocationConfigured()) return false
            val targetLat = profile.locationLatitude
            val targetLon = profile.locationLongitude
            if (targetLat != null && targetLon != null) {
                return abs(cached.latitude - targetLat) < 0.05 && abs(cached.longitude - targetLon) < 0.05
            }
            val city = profile.locationCity.trim().removeSuffix("市")
            return city.isNotEmpty() && cached.locationLabel.contains(city, ignoreCase = true)
        }

        // Exact-only standalone district aliases (NEVER substring-matched inside another city like "长春市朝阳区"!)
        private val EXACT_ONLY_DISTRICTS: Map<String, ResolvedGeoLocation> = mapOf(
            "海淀" to ResolvedGeoLocation("北京", "海淀区", 39.9593, 116.2981),
            "朝阳" to ResolvedGeoLocation("北京", "朝阳区", 39.9219, 116.4435),
            "西城" to ResolvedGeoLocation("北京", "西城区", 39.9123, 116.3659),
            "东城" to ResolvedGeoLocation("北京", "东城区", 39.9284, 116.4164),
            "昌平" to ResolvedGeoLocation("北京", "昌平区", 40.2207, 116.2312),
            "通州" to ResolvedGeoLocation("北京", "通州区", 39.9097, 116.6564),
            "大兴" to ResolvedGeoLocation("北京", "大兴区", 39.7269, 116.3414),
            "浦东" to ResolvedGeoLocation("上海", "浦东新区", 31.2215, 121.5444),
            "徐汇" to ResolvedGeoLocation("上海", "徐汇区", 31.1885, 121.4365),
            "南山" to ResolvedGeoLocation("深圳", "南山区", 22.5333, 113.9304),
            "福田" to ResolvedGeoLocation("深圳", "福田区", 22.5229, 114.0545),
            "天河" to ResolvedGeoLocation("广州", "天河区", 23.1246, 113.3614),
            "余杭" to ResolvedGeoLocation("杭州", "余杭区", 30.4188, 120.2994),
            "西湖" to ResolvedGeoLocation("杭州", "西湖区", 30.2596, 120.1303),
        )

        private val BUILT_IN_CN_CITIES: List<Pair<List<String>, ResolvedGeoLocation>> = listOf(
            listOf("北京海淀") to ResolvedGeoLocation("北京", "海淀区", 39.9593, 116.2981),
            listOf("北京朝阳") to ResolvedGeoLocation("北京", "朝阳区", 39.9219, 116.4435),
            listOf("北京西城") to ResolvedGeoLocation("北京", "西城区", 39.9123, 116.3659),
            listOf("北京东城") to ResolvedGeoLocation("北京", "东城区", 39.9284, 116.4164),
            listOf("北京昌平") to ResolvedGeoLocation("北京", "昌平区", 40.2207, 116.2312),
            listOf("北京通州") to ResolvedGeoLocation("北京", "通州区", 39.9097, 116.6564),
            listOf("北京大兴") to ResolvedGeoLocation("北京", "大兴区", 39.7269, 116.3414),
            listOf("北京", "beijing") to ResolvedGeoLocation("北京", "", 39.9042, 116.4074),
            listOf("上海浦东") to ResolvedGeoLocation("上海", "浦东新区", 31.2215, 121.5444),
            listOf("上海徐汇") to ResolvedGeoLocation("上海", "徐汇区", 31.1885, 121.4365),
            listOf("上海", "shanghai") to ResolvedGeoLocation("上海", "", 31.2304, 121.4737),
            listOf("深圳南山") to ResolvedGeoLocation("深圳", "南山区", 22.5333, 113.9304),
            listOf("深圳福田") to ResolvedGeoLocation("深圳", "福田区", 22.5229, 114.0545),
            listOf("深圳", "shenzhen") to ResolvedGeoLocation("深圳", "", 22.5431, 114.0579),
            listOf("广州天河") to ResolvedGeoLocation("广州", "天河区", 23.1246, 113.3614),
            listOf("广州", "guangzhou") to ResolvedGeoLocation("广州", "", 23.1291, 113.2644),
            listOf("杭州余杭") to ResolvedGeoLocation("杭州", "余杭区", 30.4188, 120.2994),
            listOf("杭州西湖") to ResolvedGeoLocation("杭州", "西湖区", 30.2596, 120.1303),
            listOf("杭州", "hangzhou") to ResolvedGeoLocation("杭州", "", 30.2741, 120.1551),
            listOf("成都", "chengdu") to ResolvedGeoLocation("成都", "", 30.5728, 104.0668),
            listOf("武汉", "wuhan") to ResolvedGeoLocation("武汉", "", 30.5928, 114.3055),
            listOf("南京", "nanjing") to ResolvedGeoLocation("南京", "", 32.0603, 118.7969),
            listOf("苏州", "suzhou") to ResolvedGeoLocation("苏州", "", 31.2989, 120.5853),
            listOf("重庆", "chongqing") to ResolvedGeoLocation("重庆", "", 29.5630, 106.5516),
            listOf("西安", "xian", "xi'an") to ResolvedGeoLocation("西安", "", 34.3416, 108.9398),
            listOf("天津", "tianjin") to ResolvedGeoLocation("天津", "", 39.0842, 117.2010),
            listOf("青岛", "qingdao") to ResolvedGeoLocation("青岛", "", 36.0671, 120.3826),
            listOf("长沙", "changsha") to ResolvedGeoLocation("长沙", "", 28.2282, 112.9388),
            listOf("郑州", "zhengzhou") to ResolvedGeoLocation("郑州", "", 34.7466, 113.6253),
            listOf("宁波", "ningbo") to ResolvedGeoLocation("宁波", "", 29.8683, 121.5440),
            listOf("厦门", "xiamen") to ResolvedGeoLocation("厦门", "", 24.4798, 118.0894),
            listOf("合肥", "hefei") to ResolvedGeoLocation("合肥", "", 31.8206, 117.2272),
            listOf("福州", "fuzhou") to ResolvedGeoLocation("福州", "", 26.0745, 119.2965),
            listOf("大连", "dalian") to ResolvedGeoLocation("大连", "", 38.9140, 121.6147),
            listOf("沈阳", "shenyang") to ResolvedGeoLocation("沈阳", "", 41.8057, 123.4315),
            listOf("长春", "changchun") to ResolvedGeoLocation("长春", "", 43.8171, 125.3235),
            listOf("哈尔滨", "harbin") to ResolvedGeoLocation("哈尔滨", "", 45.8038, 126.5349),
            listOf("济南", "jinan") to ResolvedGeoLocation("济南", "", 36.6512, 117.1201),
            listOf("昆明", "kunming") to ResolvedGeoLocation("昆明", "", 25.0389, 102.7183),
            listOf("三亚", "sanya") to ResolvedGeoLocation("三亚", "", 18.2528, 109.5119),
            listOf("海口", "haikou") to ResolvedGeoLocation("海口", "", 20.0440, 110.1999),
            listOf("中山", "zhongshan") to ResolvedGeoLocation("中山", "", 22.5176, 113.3926),
            listOf("珠海", "zhuhai") to ResolvedGeoLocation("珠海", "", 22.2710, 113.5767),
            listOf("佛山", "foshan") to ResolvedGeoLocation("佛山", "", 23.0215, 113.1214),
            listOf("东莞", "dongguan") to ResolvedGeoLocation("东莞", "", 23.0207, 113.7518),
            listOf("惠州", "huizhou") to ResolvedGeoLocation("惠州", "", 23.1118, 114.4162),
            listOf("江门", "jiangmen") to ResolvedGeoLocation("江门", "", 22.5787, 113.0819),
            listOf("石家庄", "shijiazhuang") to ResolvedGeoLocation("石家庄", "", 38.0428, 114.5149),
            listOf("无锡", "wuxi") to ResolvedGeoLocation("无锡", "", 31.4912, 120.3119),
            listOf("常州", "changzhou") to ResolvedGeoLocation("常州", "", 31.8107, 119.9741),
            listOf("温州", "wenzhou") to ResolvedGeoLocation("温州", "", 27.9943, 120.6994),
            listOf("嘉兴", "jiaxing") to ResolvedGeoLocation("嘉兴", "", 30.7468, 120.7555),
            listOf("太原", "taiyuan") to ResolvedGeoLocation("太原", "", 37.8706, 112.5489),
            listOf("南昌", "nanchang") to ResolvedGeoLocation("南昌", "", 28.6820, 115.8579),
            listOf("南宁", "nanning") to ResolvedGeoLocation("南宁", "", 22.8170, 108.3665),
            listOf("贵阳", "guiyang") to ResolvedGeoLocation("贵阳", "", 26.6470, 106.6302),
            listOf("兰州", "lanzhou") to ResolvedGeoLocation("兰州", "", 36.0611, 103.8343),
            listOf("乌鲁木齐", "urumqi") to ResolvedGeoLocation("乌鲁木齐", "", 43.8256, 87.6168),
            listOf("呼和浩特", "hohhot") to ResolvedGeoLocation("呼和浩特", "", 40.8426, 111.7492),
            listOf("澳门", "macau") to ResolvedGeoLocation("澳门", "", 22.1987, 113.5439),
            listOf("台北", "taipei") to ResolvedGeoLocation("台北", "", 25.0330, 121.5654),
            listOf("香港", "hong kong") to ResolvedGeoLocation("香港", "", 22.3193, 114.1694),
            listOf("丽江", "lijiang") to ResolvedGeoLocation("丽江", "", 26.8721, 100.2299),
            listOf("拉萨", "lhasa") to ResolvedGeoLocation("拉萨", "", 29.6500, 91.1000),
            listOf("桂林", "guilin") to ResolvedGeoLocation("桂林", "", 25.2736, 110.2900),
            listOf("大理", "dali") to ResolvedGeoLocation("大理", "", 25.6065, 100.2676),
            listOf("东京", "tokyo") to ResolvedGeoLocation("东京", "", 35.6762, 139.6503, "Asia/Tokyo"),
            listOf("新加坡", "singapore") to ResolvedGeoLocation("新加坡", "", 1.3521, 103.8198, "Asia/Singapore"),
            listOf("曼谷", "bangkok") to ResolvedGeoLocation("曼谷", "", 13.7563, 100.5018, "Asia/Bangkok"),
        )

        private val CITY_EXTRACT_REGEX = Regex("""(?:[\u4e00-\u9fa5]{2,5}(?:省|自治区))?([\u4e00-\u9fa5]{2,5}市)([\u4e00-\u9fa5]{1,5}(?:区|县|镇))?""")

        /**
         * Safely derives a city/district label from Mi Home `address` (truncating any street/door details)
         * or nearest-neighbor Chinese city coordinates (< ~85km), never leaking residential addresses.
         */
        internal fun inferCityAndDistrictSafely(
            rawAddress: String,
            latitude: Double,
            longitude: Double,
            fallbackName: String = "",
        ): Pair<String, String> {
            val trimmedAddr = rawAddress.trim()
            if (trimmedAddr.isNotEmpty()) {
                val m = CITY_EXTRACT_REGEX.find(trimmedAddr)
                if (m != null) {
                    val city = m.groupValues[1].removeSuffix("市").trim()
                    val dist = m.groupValues.getOrNull(2).orEmpty().trim()
                    if (city.isNotEmpty()) return city to dist
                }
            }
            val nearest = BUILT_IN_CN_CITIES
                .map { (_, loc) -> loc to hypot(loc.latitude - latitude, loc.longitude - longitude) }
                .minByOrNull { it.second }
            if (nearest != null && nearest.second <= 0.8) {
                return nearest.first.city to ""
            }
            val fallback = fallbackName.trim().ifEmpty { String.format(Locale.US, "%.2f,%.2f", latitude, longitude) }
            return fallback to ""
        }

        internal fun findBuiltInChinaCity(rawQuery: String): ResolvedGeoLocation? {
            val norm = rawQuery.lowercase()
                .replace("省", "")
                .replace("市", "")
                .replace("区", "")
                .replace("新区", "")
                .replace(" ", "")
                .replace("·", "")
                .replace(",", "")
                .trim()
            if (norm.isEmpty()) return null
            // 1. Exact standalone district match (e.g. "海淀" / "朝阳区" alone without another city!)
            EXACT_ONLY_DISTRICTS[norm]?.let { return it }
            // 2. Compound `city+district` or full city name match (compound entries come before parent city entries!)
            for ((keys, loc) in BUILT_IN_CN_CITIES) {
                if (keys.any { k -> norm == k || norm.contains(k) }) {
                    return loc
                }
            }
            return null
        }
    }
}
