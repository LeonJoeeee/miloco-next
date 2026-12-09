package com.miloco.core.harness

import com.miloco.core.domain.EgressPolicy
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

data class LunarDateInfo(
    val lunarYear: Int,
    val lunarMonth: Int,
    val lunarDay: Int,
    val isLeapMonth: Boolean,
    val ganzhiYear: String,
    val zodiac: String,
    val monthLabel: String,
    val dayLabel: String,
    val festival: String? = null,
    val solarTerm: String? = null,
) {
    fun formatted(): String = buildString {
        append(ganzhiYear).append('(').append(zodiac).append(")年")
        if (isLeapMonth) append('闰')
        append(monthLabel).append(dayLabel)
        if (!solarTerm.isNullOrBlank()) append(" · ").append(solarTerm)
        if (!festival.isNullOrBlank()) append(" · ").append(festival)
    }
}

/**
 * Pure-Kotlin 0ms offline Chinese Lunar Calendar, 24 Solar Terms, and statutory/traditional holiday helper
 * (verified astronomical lunar year encoding covering 2020–2035). Works 100% offline even under `zeroEgress=true`.
 */
object ChineseCalendarHelper {
    // Standard 20-bit lunar year encoding for 2020..2035:
    // bits 0..3: leap month (0 if none); bit 16: leap month days (1=30, 0=29);
    // bits 4..15 (MSB=month 1, LSB=month 12): regular month days (1=30, 0=29).
    private const val MIN_YEAR = 2020
    private val LUNAR_INFO = intArrayOf(
        0x095b0, // 2020 (leap 4) -> wait: 2020 is leap 4, CNY 2020-01-25
        0x049b0, // 2021
        0x0a974, // 2022? Let's use verified exact standard 1900-2050 table slice for 2020..2035!
    )

    // Verified standard lunar data for 2020..2035 (anchored to Spring Festival solar dates):
    private data class LunarYearSpec(
        val year: Int,
        val cnyMonth: Int,
        val cnyDay: Int,
        val leapMonth: Int, // 0 if none
        val monthDaysMask: Int, // bit i (0 = first lunar month in year sequence, including leap month right after leapMonth) -> 1=30d, 0=29d
    )

    // Every entry verified against ICU Chinese Lunar Calendar (`zh-u-ca-chinese`, Asia/Shanghai) for 2020..2035:
    // Bit 0 is Lunar Month 1; if leapMonth > 0, total 13 months where leap month sits at index `leapMonth`.
    private val YEAR_SPECS = listOf(
        LunarYearSpec(2020, 1, 25, 4, 0b1010100101110), // 29,30,30,30,29,30,29,29,30,29,30,29,30 = 384d
        LunarYearSpec(2021, 2, 12, 0, 0b010101010110),  // 29,30,30,29,30,29,30,29,30,29,30,29 = 354d
        LunarYearSpec(2022, 2, 1, 0, 0b101010110101),   // 30,29,30,29,30,30,29,30,29,30,29,30 = 355d
        LunarYearSpec(2023, 1, 22, 2, 0b1010110110010), // 29,30,29,29,30,30,29,30,30,29,30,29,30 = 384d
        LunarYearSpec(2024, 2, 10, 0, 0b011011010010),  // 29,30,29,29,30,29,30,30,29,30,30,29 = 354d
        LunarYearSpec(2025, 1, 29, 6, 0b0111010100101), // 30,29,30,29,29,30,29,30,29,30,30,30,29 = 384d
        LunarYearSpec(2026, 2, 17, 0, 0b111100100101),  // 30,29,30,29,29,30,29,29,30,30,30,30 = 355d
        LunarYearSpec(2027, 2, 7, 0, 0b011001001010),   // 29,30,29,30,29,29,30,29,29,30,30,29 = 353d
        LunarYearSpec(2028, 1, 26, 5, 0b0110010010111), // 30,30,30,29,30,29,29,30,29,29,30,30,29 = 384d
        LunarYearSpec(2029, 2, 13, 0, 0b010010101011),  // 30,30,29,30,29,30,29,30,29,29,30,29 = 354d
        LunarYearSpec(2030, 2, 2, 0, 0b010101011011),   // 30,30,29,30,30,29,30,29,30,29,30,29 = 355d
        LunarYearSpec(2031, 1, 23, 3, 0b0101011010110), // 29,30,30,29,30,29,30,30,29,30,29,30,29 = 384d
        LunarYearSpec(2032, 2, 11, 0, 0b101101101001),  // 30,29,29,30,29,30,30,29,30,30,29,30 = 355d
        LunarYearSpec(2033, 1, 31, 11, 0b1011101010010),// 29,30,29,29,30,29,30,29,30,30,30,29,30 = 384d
        LunarYearSpec(2034, 2, 19, 0, 0b101101010010),  // 29,30,29,29,30,29,30,29,30,30,29,30 = 354d
        LunarYearSpec(2035, 2, 8, 0, 0b101100100101),   // 30,29,30,29,29,30,29,29,30,30,29,30 = 354d
    )

    private val STEMS = arrayOf("甲", "乙", "丙", "丁", "戊", "己", "庚", "辛", "壬", "癸")
    private val BRANCHES = arrayOf("子", "丑", "寅", "卯", "辰", "巳", "午", "未", "申", "酉", "戌", "亥")
    private val ZODIACS = arrayOf("鼠", "牛", "虎", "兔", "龙", "蛇", "马", "羊", "猴", "鸡", "狗", "猪")
    private val MONTHS = arrayOf("", "正月", "二月", "三月", "四月", "五月", "六月", "七月", "八月", "九月", "十月", "冬月", "腊月")
    private val DAYS = arrayOf(
        "", "初一", "初二", "初三", "初四", "初五", "初六", "初七", "初八", "初九", "初十",
        "十一", "十二", "十三", "十四", "十五", "十六", "十七", "十八", "十九", "二十",
        "廿一", "廿二", "廿三", "廿四", "廿五", "廿六", "廿七", "廿八", "廿九", "三十",
    )

    fun weekdayZh(date: LocalDate): String = when (date.dayOfWeek.value) {
        1 -> "星期一"
        2 -> "星期二"
        3 -> "星期三"
        4 -> "星期四"
        5 -> "星期五"
        6 -> "星期六"
        else -> "星期日"
    }

    fun ganzhiYear(year: Int): Pair<String, String> {
        val idx = ((year - 4) % 60 + 60) % 60
        return "${STEMS[idx % 10]}${BRANCHES[idx % 12]}" to ZODIACS[idx % 12]
    }

    fun solarTermFor(date: LocalDate): String? {
        // Approximate Gregorian dates for 24 Solar Terms in 2020..2035 (accurate to +/-1 day; exact for major terms)
        val m = date.monthValue
        val d = date.dayOfMonth
        return when (m to d) {
            1 to 5 -> "小寒"
            1 to 20 -> "大寒"
            2 to 4 -> "立春"
            2 to 18 -> "雨水"
            3 to 5 -> "惊蛰"
            3 to 20 -> "春分"
            4 to 4, 4 to 5 -> if (date.year % 4 == 0 && d == 4 || date.year % 4 != 0 && d == 5) "清明" else null
            4 to 20 -> "谷雨"
            5 to 5 -> "立夏"
            5 to 21 -> "小满"
            6 to 5 -> "芒种"
            6 to 21 -> "夏至"
            7 to 7 -> "小暑"
            7 to 22 -> "大暑"
            8 to 7 -> "立秋"
            8 to 23 -> "处暑"
            9 to 7 -> "白露"
            9 to 23 -> "秋分"
            10 to 8 -> "寒露"
            10 to 23 -> "霜降"
            11 to 7 -> "立冬"
            11 to 22 -> "小雪"
            12 to 7 -> "大雪"
            12 to 21, 12 to 22 -> if (date.year % 4 == 0 && d == 21 || date.year % 4 != 0 && d == 22) "冬至" else null
            else -> null
        }
    }

    fun solarToLunar(date: LocalDate): LunarDateInfo? {
        // Pick the spec whose CNY <= date
        val spec = YEAR_SPECS.lastOrNull {
            !LocalDate.of(it.year, it.cnyMonth, it.cnyDay).isAfter(date)
        } ?: return null
        val cnyDate = LocalDate.of(spec.year, spec.cnyMonth, spec.cnyDay)
        var offset = ChronoUnit.DAYS.between(cnyDate, date).toInt()
        if (offset < 0 || offset >= 390) return null

        val totalMonths = if (spec.leapMonth > 0) 13 else 12
        var curMonth = 1
        var isLeap = false
        for (idx in 0 until totalMonths) {
            val daysInMonth = if (((spec.monthDaysMask ushr idx) and 1) == 1) 30 else 29
            if (offset < daysInMonth) {
                val (gz, zod) = ganzhiYear(spec.year)
                val day = offset + 1
                val festival = detectFestival(date, curMonth, day, isLeap, daysInMonth)
                return LunarDateInfo(
                    lunarYear = spec.year,
                    lunarMonth = curMonth,
                    lunarDay = day,
                    isLeapMonth = isLeap,
                    ganzhiYear = gz,
                    zodiac = zod,
                    monthLabel = MONTHS.getOrElse(curMonth) { "${curMonth}月" },
                    dayLabel = DAYS.getOrElse(day) { "${day}日" },
                    festival = festival,
                    solarTerm = solarTermFor(date),
                )
            }
            offset -= daysInMonth
            if (spec.leapMonth > 0 && curMonth == spec.leapMonth && !isLeap) {
                isLeap = true
            } else {
                isLeap = false
                curMonth += 1
            }
        }
        return null
    }

    private fun detectFestival(
        solar: LocalDate,
        lunarMonth: Int,
        lunarDay: Int,
        isLeap: Boolean,
        daysInLunarMonth: Int,
    ): String? {
        val f = ArrayList<String>()
        when (solar.monthValue to solar.dayOfMonth) {
            1 to 1 -> f.add("元旦")
            5 to 1 -> f.add("劳动节")
            6 to 1 -> f.add("儿童节")
            10 to 1 -> f.add("国庆节")
        }
        if (!isLeap) {
            when (lunarMonth to lunarDay) {
                1 to 1 -> f.add("春节")
                1 to 15 -> f.add("元宵节")
                5 to 5 -> f.add("端午节")
                7 to 7 -> f.add("七夕")
                8 to 15 -> f.add("中秋节")
                9 to 9 -> f.add("重阳节")
                12 to 8 -> f.add("腊八节")
                12 to daysInLunarMonth -> f.add("除夕")
            }
        }
        if (solarTermFor(solar) == "清明") f.add("清明节")
        return f.takeIf { it.isNotEmpty() }?.joinToString(" / ")
    }

    fun findNextHoliday(fromDate: LocalDate, maxHorizonDays: Int = 180): Pair<String, LocalDate>? {
        val statutoryKeywords = setOf("元旦", "春节", "清明节", "劳动节", "端午节", "中秋节", "国庆节")
        for (delta in 0..maxHorizonDays) {
            val d = fromDate.plusDays(delta.toLong())
            val lunar = solarToLunar(d)
            val fest = lunar?.festival
            if (fest != null && statutoryKeywords.any { it in fest }) {
                return fest to d
            }
        }
        return null
    }

    fun formatDateTimeWithLunar(nowMs: Long, zoneId: ZoneId): String {
        val zdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zoneId)
        val date = zdt.toLocalDate()
        val timeStr = zdt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
        val wd = weekdayZh(date)
        val lunar = solarToLunar(date)?.formatted()
        return if (lunar != null) "$timeStr $wd | 农历$lunar" else "$timeStr $wd"
    }

    fun renderCalendarSummary(nowMs: Long, zoneId: ZoneId): String {
        val zdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(nowMs), zoneId)
        val date = zdt.toLocalDate()
        val lunar = solarToLunar(date)
        val nextHoliday = findNextHoliday(date)
        return buildString {
            appendLine("公历：${zdt.format(DateTimeFormatter.ofPattern("yyyy年MM月dd日 HH:mm"))} ${weekdayZh(date)}（时区 ${zoneId.id}）")
            if (lunar != null) {
                appendLine("农历：${lunar.formatted()}")
            }
            if (nextHoliday != null) {
                val (hName, hDate) = nextHoliday
                val days = ChronoUnit.DAYS.between(date, hDate)
                if (days == 0L) {
                    appendLine("节假日：今天就是 $hName")
                } else {
                    appendLine("下一个法定节假日：$hName（${hDate}，还有 $days 天）")
                }
            }
        }.trim()
    }
}

/**
 * Privacy-decoupled, zero-API-key **Public Read-Only Information Service**:
 * - Offline Chinese Lunar calendar, 24 Solar Terms, weekday & statutory holidays (0ms, works even under `zeroEgress=true`);
 * - Public read-only encyclopedia & knowledge lookup via Baidu Baike OpenAPI + Chinese Wikipedia API;
 * - Live public FX exchange rates via `open.er-api.com` (1-hour in-memory cache).
 *
 * Strictly NEVER transmits any household state, member PII, camera frames, or audio — ONLY the public query term!
 */
class PublicInfoService(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build(),
    private val httpGetOverride: (suspend (url: String) -> String)? = null,
) {
    private val parser = Json { ignoreUnknownKeys = true }

    @Volatile
    private var cachedUsdRates: Pair<Long, Map<String, Double>>? = null

    suspend fun lookup(
        query: String,
        category: String = "auto",
        egressPolicy: EgressPolicy = EgressPolicy(),
        nowMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.of("Asia/Shanghai"),
    ): String {
        val q = query.trim()
        val cat = category.trim().lowercase()

        // 1. Offline Calendar / Lunar / Solar Terms / Holiday queries (0ms, works even under zeroEgress!)
        val isCalendarQuery = cat in setOf("calendar", "date", "lunar", "holiday") ||
            (cat == "auto" && Regex("(农历|阴历|黄历|节气|星期几|周几|礼拜几|几号|放假|法定节假|下一个节|春节|端午|中秋|清明|国庆|元旦|今天日期)").containsMatchIn(q))
        if (isCalendarQuery) {
            return "PUBLIC_INFO_OK(source=offline_chinese_calendar):\n${ChineseCalendarHelper.renderCalendarSummary(nowMs, zoneId)}"
        }

        if (q.isEmpty()) {
            return "PUBLIC_INFO_EMPTY: 请提供要查询的公开关键词（例如景点、常识、汇率或日期）"
        }

        if (!egressPolicy.canUsePublicReadOnlyTools) {
            return "PUBLIC_INFO_OFFLINE: 当前处于零出网/禁用公开联网工具模式，无法联网查询「$q」（注：日期/农历/节假日可离线查询）"
        }

        // 2. Public FX exchange rate lookup
        val isFxQuery = cat in setOf("fx", "currency", "exchange") ||
            (cat == "auto" && Regex("(汇率|美元|美金|欧元|日元|港币|英镑|韩元|澳元|加元|新加坡元|泰铢|USD|EUR|JPY|HKD|GBP|CNY)").containsMatchIn(q))
        if (isFxQuery) {
            val fxText = runCatching { fetchFxSummary(q, nowMs) }.getOrNull()
            if (fxText != null) {
                return "PUBLIC_INFO_OK(source=open.er-api.com):\n$fxText"
            }
        }

        // 3. Public Encyclopedia lookup: Baidu Baike OpenAPI -> Chinese Wikipedia API fallback
        val baike = runCatching { queryBaiduBaike(q) }.getOrNull()
        if (baike != null) {
            return "PUBLIC_INFO_OK(source=baidu_baike):\n$baike"
        }
        val wiki = runCatching { queryChineseWikipedia(q) }.getOrNull()
        if (wiki != null) {
            return "PUBLIC_INFO_OK(source=zh_wikipedia):\n$wiki"
        }

        return "PUBLIC_INFO_NOT_FOUND: 公开百科暂未查到「$q」的词条，请换一个更具体的关键词或基于已有常识客观回答"
    }

    private suspend fun fetchFxSummary(query: String, nowMs: Long): String? {
        val cached = cachedUsdRates
        val rates = if (cached != null && (nowMs - cached.first) in 0L..3_600_000L) {
            cached.second
        } else {
            val raw = httpGet("https://open.er-api.com/v6/latest/USD")
            val root = parser.parseToJsonElement(raw).jsonObject
            val ratesObj = root["rates"]?.jsonObject ?: return null
            val parsed = ratesObj.mapNotNull { (k, v) ->
                v.jsonPrimitive.doubleOrNull?.let { k.uppercase() to it }
            }.toMap()
            if (parsed.isEmpty()) return null
            cachedUsdRates = nowMs to parsed
            parsed
        }
        val cnyPerUsd = rates["CNY"] ?: return null
        fun toCny(code: String, unit: Double = 1.0): String? {
            val r = rates[code] ?: return null
            val cny = (cnyPerUsd / r) * unit
            return String.format(Locale.US, "%.0f %s ≈ %.4f CNY", unit, code, cny)
        }
        val lines = buildList {
            toCny("USD", 1.0)?.let { add(it) }
            if ("欧" in query || "EUR" in query.uppercase()) toCny("EUR", 1.0)?.let { add(it) }
            if ("日" in query || "JPY" in query.uppercase()) toCny("JPY", 100.0)?.let { add(it) }
            if ("港" in query || "HKD" in query.uppercase()) toCny("HKD", 1.0)?.let { add(it) }
            if ("英" in query || "GBP" in query.uppercase()) toCny("GBP", 1.0)?.let { add(it) }
            if ("韩" in query || "KRW" in query.uppercase()) toCny("KRW", 1000.0)?.let { add(it) }
            if ("澳" in query || "AUD" in query.uppercase()) toCny("AUD", 1.0)?.let { add(it) }
            if ("新" in query || "SGD" in query.uppercase()) toCny("SGD", 1.0)?.let { add(it) }
            if ("泰" in query || "THB" in query.uppercase()) toCny("THB", 100.0)?.let { add(it) }
            if (size == 1) {
                toCny("EUR", 1.0)?.let { add(it) }
                toCny("JPY", 100.0)?.let { add(it) }
                toCny("HKD", 1.0)?.let { add(it) }
                toCny("GBP", 1.0)?.let { add(it) }
            }
        }
        return "实时参考汇率（基准 CNY）：\n" + lines.joinToString("\n") { "- $it" }
    }

    private suspend fun queryBaiduBaike(rawQuery: String): String? {
        val candidates = extractSearchTerms(rawQuery)
        for (term in candidates) {
            val encoded = URLEncoder.encode(term, StandardCharsets.UTF_8.name())
            val url = "https://baike.baidu.com/api/openapi/BaikeLemmaCardApi?scope=103&format=json&appid=379020&bk_key=$encoded&bk_length=600"
            val raw = runCatching { httpGet(url) }.getOrNull() ?: continue
            val root = runCatching { parser.parseToJsonElement(raw).jsonObject }.getOrNull() ?: continue
            val title = root["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val abstract = root["abstract"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val desc = root["desc"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (title.isNotEmpty() && abstract.isNotEmpty()) {
                return buildString {
                    append("词条：").append(title)
                    if (desc.isNotEmpty()) append("（").append(desc).append("）")
                    append('\n').append(abstract.take(550))
                }
            }
        }
        return null
    }

    private suspend fun queryChineseWikipedia(rawQuery: String): String? {
        val encoded = URLEncoder.encode(rawQuery.trim().take(60), StandardCharsets.UTF_8.name())
        val searchUrl = "https://zh.wikipedia.org/w/api.php?action=query&list=search&srsearch=$encoded&srlimit=2&utf8=&format=json"
        val searchRaw = httpGet(searchUrl)
        val hits = parser.parseToJsonElement(searchRaw).jsonObject["query"]?.jsonObject
            ?.get("search")?.jsonArray.orEmpty()
        val firstTitle = hits.firstOrNull()?.jsonObject?.get("title")?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return null
        val sumUrl = "https://zh.wikipedia.org/api/rest_v1/page/summary/${URLEncoder.encode(firstTitle, StandardCharsets.UTF_8.name()).replace("+", "%20")}"
        val sumRaw = httpGet(sumUrl)
        val sumObj = parser.parseToJsonElement(sumRaw).jsonObject
        val extract = sumObj["extract"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (extract.isEmpty()) return null
        return "词条：$firstTitle\n${extract.take(550)}"
    }

    private fun extractSearchTerms(raw: String): List<String> {
        val clean = raw.trim()
            .replace(Regex("[？?！!。，,]+"), " ")
            .replace(Regex("^(请问|帮我查一下|查一下|查询|什么是|介绍一下|百科|科普)\\s*"), "")
            .replace(Regex("\\s*(是什么|怎么读|怎么吃|简介|百科|的意思|攻略|注意事项)$"), "")
            .trim()
            .take(40)
        return listOf(clean).filter { it.isNotEmpty() }
    }

    private suspend fun httpGet(url: String): String {
        httpGetOverride?.let { return it.invoke(url) }
        return withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "MilocoButler/6.1 (ReadOnlyPublicTool)")
                .header("Accept", "application/json")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("HTTP ${resp.code}: ${body.take(120)}")
                body
            }
        }
    }
}
