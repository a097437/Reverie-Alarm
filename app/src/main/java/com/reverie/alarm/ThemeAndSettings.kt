package com.reverie.alarm

import androidx.compose.material3.Icon
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

// ============================================================================
// 1. 動態主題引擎（與網頁版 applyThemeSettings 相同的算法）
//    色彩模式 × 背景基底風格 × 強調色 × 對比度 → 一組畫面顏色
// ============================================================================

/** 目前安裝的版本（例如 v2.7.0）：直接取自 build.gradle 的 versionName，發版時不用另外改 */
const val APP_VERSION = "v" + BuildConfig.VERSION_NAME

/** 全域文字縮放（設定頁的「舒適大字」），由 MainActivity 套用到整個 App */
object UiScale {
    var fontScale by mutableFloatStateOf(1f)
}
const val APP_BUILD_DATE = "2026.11.24"

data class ThemePalette(
    val title: String,
    val bgBase: Color,
    val bgCard: Color,
    val bgElevated: Color,
    val borderColor: Color,
    /** 主題色：已自動加深到「白字放在上面」對比 ≥ 4.5，可直接當按鈕底色 */
    val accent: Color,
    val textMain: Color,
    val textMuted: Color,
    val isDark: Boolean,
    val calCellBg: Color,
    val calCellText: Color,
    val isCalCellLight: Boolean,
    /** 主題色當「文字」用（連結、標題）：對卡片底色對比 ≥ 4.5 */
    val accentText: Color = accent,
    /** 使用者在色盤選的原始主題色（只用來顯示色碼／色票） */
    val accentRaw: Color = accent
)

// ============================================================================
// 對比度工具（WCAG 2.1）：讓任何顏色在目前的底色上自動變成看得清楚的深淺
// ============================================================================

private fun srgbToLinear(c: Float): Double {
    val v = c.toDouble()
    return if (v <= 0.04045) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)
}

fun relativeLuminance(c: Color): Double =
    0.2126 * srgbToLinear(c.red) + 0.7152 * srgbToLinear(c.green) + 0.0722 * srgbToLinear(c.blue)

fun contrastRatio(a: Color, b: Color): Double {
    val la = relativeLuminance(a); val lb = relativeLuminance(b)
    return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
}

// 對比度的計算結果快取：同一組顏色在畫面上會被算很多次（月曆每一格、每個按鈕），
// 每次都要跑最多 20 輪含 pow 的迴圈；查表後重組時幾乎不花時間
private class ContrastKey(val fg: ULong, val bg: ULong, val min: Double) {
    override fun equals(other: Any?): Boolean = other is ContrastKey && other.fg == fg && other.bg == bg && other.min == min
    override fun hashCode(): Int = (fg.hashCode() * 31 + bg.hashCode()) * 31 + min.hashCode()
}

private val contrastCache = object : LinkedHashMap<ContrastKey, Color>(256, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ContrastKey, Color>?): Boolean = size > 512
}

private inline fun cachedContrast(key: ContrastKey, compute: () -> Color): Color {
    synchronized(contrastCache) { contrastCache[key] }?.let { return it }
    val c = compute()
    synchronized(contrastCache) { contrastCache[key] = c }
    return c
}

/** 把顏色往黑（淺底）或往白（深底）調，直到對 bg 的對比 ≥ min；色相大致不變 */
fun Color.readableOn(bg: Color, min: Double = 4.5): Color = cachedContrast(ContrastKey(value, bg.value, min)) {
    val base = this.copy(alpha = 1f)
    if (contrastRatio(base, bg) >= min) return@cachedContrast base
    val target = if (relativeLuminance(bg) > 0.18) Color.Black else Color.White
    var t = 0.05f
    while (t <= 1f) {
        val c = mixColor(target, t, base)
        if (contrastRatio(c, bg) >= min) return@cachedContrast c
        t += 0.05f
    }
    target
}

/** 把顏色加深到「白字放上去」對比 ≥ min（按鈕、實心圓圈用） */
// 快取鍵的 min 用負數，和 readableOn 的鍵分開（readableOn 的 min 一定 ≥ 0）
fun Color.darkenForWhiteText(min: Double = 4.5): Color = cachedContrast(ContrastKey(value, 0uL, -(min + 1.0))) {
    val base = this.copy(alpha = 1f)
    var t = 0f
    while (t <= 1f) {
        val c = mixColor(Color.Black, t, base)
        if (contrastRatio(Color.White, c) >= min) return@cachedContrast c
        t += 0.05f
    }
    Color.Black
}

/** 目前這一區的底色（整個 App 預設是卡片底色；月曆格子裡改成網格底色） */
data class SurfaceInfo(val bg: Color, val isLight: Boolean)

val LocalSurface = compositionLocalOf { SurfaceInfo(Color.White, true) }

/**
 * 依目前區域底色自動調整成看得清楚的顏色。
 * 參考底色比實際底色多留一點餘裕（膠囊有 15% 同色底），所以目標用 5.0。
 */
@Composable
@ReadOnlyComposable
fun Color.readable(min: Double = 5.0): Color = readableOn(LocalSurface.current.bg, min)

/** 班別膠囊：淺色底用深一階文字（同網頁版 text-*-700），深色底用原本的淺色字（text-*-300） */
fun ShiftType.chipText(lightBg: Boolean): Color = if (!lightBg) badgeText else when (this) {
    ShiftType.EARLY -> Color(0xFF92400E)
    ShiftType.EVENING -> Color(0xFF1D4ED8)
    ShiftType.NIGHT -> Color(0xFF7E22CE)
    ShiftType.OFF -> Color(0xFF065F46)
    ShiftType.CUSTOM -> Color(0xFF334155)
}

fun ShiftType.chipBg(lightBg: Boolean): Color = if (lightBg) accentDot.copy(alpha = 0.16f) else badgeBg

fun ShiftType.chipBorder(lightBg: Boolean): Color = accentDot.copy(alpha = if (lightBg) 0.55f else 0.35f)

@Composable
@ReadOnlyComposable
fun ShiftType.chipText(): Color = chipText(LocalSurface.current.isLight)

@Composable
@ReadOnlyComposable
fun ShiftType.chipBg(): Color = chipBg(LocalSurface.current.isLight)

@Composable
@ReadOnlyComposable
fun ShiftType.chipBorder(): Color = chipBorder(LocalSurface.current.isLight)

data class NamedSwatch(val name: String, val hex: String)

/** 強調色：18 款低彩度莫蘭迪色，依色相排成一圈（原本 9 款的色碼不變，舊設定照樣對得上） */
val MORANDI_SWATCHES get() = listOf(
    NamedSwatch(tr("胭脂紅"), "#9E5A5E"),
    NamedSwatch(tr("乾燥玫瑰"), "#A96E70"),
    NamedSwatch(tr("蜜桃杏"), "#C48A76"),
    NamedSwatch(tr("焦糖陶土"), "#B87A62"),
    NamedSwatch(tr("琥珀蜂蜜"), "#B48E58"),
    NamedSwatch(tr("燕麥暖沙"), "#A68A64"),
    NamedSwatch(tr("橄欖金"), "#94905A"),
    NamedSwatch(tr("抹茶拿鐵"), "#88986A"),
    NamedSwatch(tr("鼠尾草綠"), "#7C9082"),
    NamedSwatch(tr("森林苔"), "#5E7D68"),
    NamedSwatch(tr("松柏深青"), "#4A7C7E"),
    NamedSwatch(tr("湖水青"), "#5E8C96"),
    NamedSwatch(tr("霧霾藍"), "#5B7C99"),
    NamedSwatch(tr("暮光靛青"), "#4F5D75"),
    NamedSwatch(tr("長春藍紫"), "#6E77A0"),
    NamedSwatch(tr("煙燻紫丁香"), "#8E7C93"),
    NamedSwatch(tr("梅子紫"), "#8A6584"),
    NamedSwatch(tr("石墨炭灰"), "#5C677D")
)

/** 色盤標題旁顯示的「名稱 · 色碼」（自訂色只顯示色碼） */
fun swatchLabel(swatches: List<NamedSwatch>, hex: String): String {
    val up = hex.uppercase()
    return swatches.firstOrNull { it.hex.equals(hex, ignoreCase = true) }?.let { "${it.name} · $up" } ?: up
}

/** 日曆格子底色：6 款深色＋6 款淺色（文字顏色會自動換深淺） */
val CALENDAR_CELL_SWATCHES get() = listOf(
    NamedSwatch(tr("深夜曜石"), "#131A2A"),
    NamedSwatch(tr("莫蘭迪灰藍"), "#1E293B"),
    NamedSwatch(tr("暖陶褐灰"), "#262220"),
    NamedSwatch(tr("墨綠森夜"), "#18231F"),
    NamedSwatch(tr("葡萄暮紫"), "#221C2A"),
    NamedSwatch(tr("石墨純黑"), "#16171B"),
    NamedSwatch(tr("象牙紙白"), "#FAF8F5"),
    NamedSwatch(tr("柔霧鼠尾草"), "#EDF2EF"),
    NamedSwatch(tr("霧藍晨光"), "#EAF0F6"),
    NamedSwatch(tr("奶茶杏仁"), "#F3EADF"),
    NamedSwatch(tr("淡櫻粉霧"), "#F6ECEC"),
    NamedSwatch(tr("極簡純白"), "#FFFFFF")
)

/** 等同 CSS color-mix(in srgb, a pct%, b) */
fun mixColor(a: Color, pctOfA: Float, b: Color): Color = Color(
    red = a.red * pctOfA + b.red * (1 - pctOfA),
    green = a.green * pctOfA + b.green * (1 - pctOfA),
    blue = a.blue * pctOfA + b.blue * (1 - pctOfA),
    alpha = 1f
)

fun colorLuminance(c: Color): Float = 0.299f * c.red + 0.587f * c.green + 0.114f * c.blue

fun buildThemePalette(p: AppPreferences, systemDark: Boolean): ThemePalette {
    val isDark = when (p.colorMode) {
        "light" -> false
        "system" -> systemDark
        else -> true
    }
    val accent = parseHexColorOrNull(p.customAccentHex) ?: Color(0xFF5B7C99)

    var bgBase: Color
    var bgCard: Color
    var bgElevated: Color
    var border: Color
    var textMain: Color
    var textMuted: Color

    if (isDark) {
        when (p.surfaceStyle) {
            "graphite" -> { bgBase = Color(0xFF0D0E11); bgCard = Color(0xFF15171C); bgElevated = Color(0xFF1E2128); border = Color(0xFF2A2E38) }
            "warm" -> { bgBase = Color(0xFF141210); bgCard = Color(0xFF1E1B18); bgElevated = Color(0xFF282420); border = Color(0xFF38322C) }
            "crisp" -> { bgBase = Color(0xFF090D16); bgCard = Color(0xFF111827); bgElevated = Color(0xFF1F2937); border = Color(0xFF334155) }
            else -> {
                bgBase = mixColor(accent, 0.08f, Color(0xFF0B0F19))
                bgCard = mixColor(accent, 0.12f, Color(0xFF131A2A))
                bgElevated = mixColor(accent, 0.16f, Color(0xFF1B2438))
                border = mixColor(accent, 0.24f, Color(0xFF232E47))
            }
        }
        textMain = Color(0xFFF1F5F9)
        textMuted = Color(0xFF94A3B8)
    } else {
        when (p.surfaceStyle) {
            "graphite" -> { bgBase = Color(0xFFF3F4F6); bgCard = Color(0xFFFFFFFF); bgElevated = Color(0xFFE5E7EB); border = Color(0xFFD1D5DB) }
            "warm" -> { bgBase = Color(0xFFF7F3EE); bgCard = Color(0xFFFCF9F5); bgElevated = Color(0xFFEFE8DF); border = Color(0xFFDDD3C5) }
            "crisp" -> { bgBase = Color(0xFFF8FAFC); bgCard = Color(0xFFFFFFFF); bgElevated = Color(0xFFF1F5F9); border = Color(0xFFCBD5E1) }
            else -> {
                bgBase = mixColor(accent, 0.06f, Color(0xFFF4F6F9))
                bgCard = Color(0xFFFFFFFF)
                bgElevated = mixColor(accent, 0.09f, Color(0xFFEEF2F6))
                border = mixColor(accent, 0.18f, Color(0xFFDCE3EC))
            }
        }
        textMain = Color(0xFF0F172A)
        textMuted = Color(0xFF475569)
    }

    // 對比度：柔和低眩光 / 標準 / 清晰高對比
    when (p.contrast) {
        "soft" -> {
            textMain = mixColor(textMain, 0.86f, bgBase)
            textMuted = mixColor(textMuted, 0.88f, bgBase)
            border = mixColor(border, 0.8f, bgBase)
        }
        "high" -> {
            textMuted = mixColor(textMuted, 0.7f, textMain)
            border = mixColor(border, 0.75f, textMuted)
        }
    }

    // 次要文字放在內層卡片上也要看得清楚（柔和模式放寬到 3.5）
    textMuted = textMuted.readableOn(bgElevated, if (p.contrast == "soft") 3.5 else 4.5)

    // 主題色：按鈕版（白字 ≥ 4.5）與文字版（對卡片 ≥ 4.5）
    val accentButton = accent.darkenForWhiteText()
    val accentText = accent.readableOn(bgCard, 4.5)

    val customCell = parseHexColorOrNull(p.customGridBgHex)
    val cellBg = customCell ?: bgCard
    val cellLight = if (customCell != null) colorLuminance(customCell) > 0.58f else !isDark
    val cellText = if (customCell != null) {
        if (cellLight) Color(0xFF0F172A) else Color(0xFFF8FAFC)
    } else textMain

    return ThemePalette(
        title = tr("自訂主題"),
        bgBase = bgBase,
        bgCard = bgCard,
        bgElevated = bgElevated,
        borderColor = border,
        accent = accentButton,
        accentText = accentText,
        accentRaw = accent,
        textMain = textMain,
        textMuted = textMuted,
        isDark = isDark,
        calCellBg = cellBg,
        calCellText = cellText,
        isCalCellLight = cellLight
    )
}

/** 舊版「莫蘭迪主題」轉換成新版設定（升級時沿用使用者原本的選擇） */
fun migrateLegacyTheme(prefs: AppPreferences, legacyName: String?): AppPreferences = when (legacyName) {
    "SAGE_FOREST" -> prefs.copy(colorMode = "dark", surfaceStyle = "tinted", customAccentHex = prefs.customAccentHex.ifBlank { "#7C9082" })
    "WARM_ESPRESSO" -> prefs.copy(colorMode = "dark", surfaceStyle = "warm", customAccentHex = prefs.customAccentHex.ifBlank { "#A68A64" })
    "MORANDI_MIST" -> prefs.copy(colorMode = "light", surfaceStyle = "warm")
    else -> prefs
}

// ============================================================================
// 2. 共用小元件
// ============================================================================

@Composable
fun SegmentedPicker(
    options: List<Pair<String, String>>,
    selected: String,
    palette: ThemePalette,
    onSelect: (String) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(palette.bgCard)
            .border(1.dp, palette.borderColor, RoundedCornerShape(12.dp))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        options.forEach { (id, label) ->
            val active = id == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (active) palette.accent else Color.Transparent)
                    .clickable { onSelect(id) }
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                IconText(
                    label,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (active) Color.White else palette.textMain.copy(alpha = 0.75f),
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
fun ToggleRow(title: String, sub: String, checked: Boolean, palette: ThemePalette, onToggle: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = palette.textMain)
            Text(sub, fontSize = 10.sp, color = palette.textMuted)
        }
        Spacer(Modifier.width(8.dp))
        Switch(
            checked = checked,
            onCheckedChange = onToggle,
            colors = SwitchDefaults.colors(checkedTrackColor = palette.accent)
        )
    }
}

@Composable
fun SectionCard(title: String, palette: ThemePalette, trailing: String? = null, content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = palette.bgElevated,
        border = BorderStroke(1.dp, palette.borderColor),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconText(title, fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, color = palette.accentText, modifier = Modifier.weight(1f, fill = false))
                if (trailing != null) Text(trailing, fontSize = 10.sp, color = palette.textMuted)
            }
            content()
        }
    }
}

@Composable
private fun SwatchDot(hex: String, selected: Boolean, ringColor: Color, onClick: () -> Unit) {
    val c = parseHexColorOrNull(hex) ?: Color.Gray
    Box(
        modifier = Modifier
            .size(if (selected) 32.dp else 28.dp)
            .clip(CircleShape)
            .background(c)
            .border(if (selected) 3.dp else 1.dp, if (selected) ringColor else Color.Gray.copy(alpha = 0.4f), CircleShape)
            .clickable { onClick() }
    )
}


/** 起床燈：起床前手電筒漸亮幾分鐘、試一次 */
@Composable
private fun SunriseSetting(prefs: AppPreferences, palette: ThemePalette, onUpdate: (AppPreferences) -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var testing by remember { mutableStateOf(false) }
    // 查詢手電筒會連到相機服務，放到背景
    val torch by androidx.compose.runtime.produceState<Result<Torch.Info?>?>(null) {
        value = Result.success(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Torch.info(context) })
    }
    Text(tr("起床燈（起床鬧鐘響之前，手電筒慢慢變亮）"), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = palette.textMuted)
    SegmentedPicker(
        SunriseLight.MINUTES.map { it.toString() to if (it == 0) tr("不開燈") else tr("{0} 分鐘", it) },
        prefs.sunriseMinutes.toString(), palette
    ) { onUpdate(prefs.copy(sunriseMinutes = it.toInt())) }
    val found = torch
    if (prefs.sunriseMinutes > 0 && found != null) {
        val t = found.getOrNull()
        Text(
            when {
                t == null -> tr("找不到手電筒，這支手機用不了起床燈")
                t.maxLevel <= 1 -> tr("這支手機的手電筒不能調亮度：不會漸亮，鬧鐘響的時候直接開燈")
                else -> tr("手機背面朝上放著效果最好。響鈴時維持最亮，貪睡或關掉鬧鐘就關燈；漸亮時自己關掉手電筒，這次就不再開")
            },
            fontSize = 10.sp, color = palette.textMuted
        )
        if (t != null && t.maxLevel > 1) Row {
            WebButton(
                if (testing) tr("漸亮中…") else tr("試一次（10 秒）"), palette,
                filled = false, icon = Tabler.Bulb, fontSize = 12.sp, vertical = 8.dp, enabled = !testing
            ) {
                testing = true
                scope.launch {
                    try {
                        if (!SunriseLight.preview(context)) AppToast.show(tr("手電筒或相機正在使用，等一下再試"))
                    } finally {
                        testing = false
                    }
                }
            }
        }
    }
}

/** 網頁版風格的底部大面板（滑入／滑出動畫由 MotionBottomSheet 負責） */
@Composable
fun BottomPanel(
    palette: ThemePalette,
    heightFraction: Float = 0.92f,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit
) {
    MotionBottomSheet(palette = palette, onDismiss = onDismiss, fixedHeightFraction = heightFraction) {
        Column(modifier = Modifier.fillMaxSize()) { content() }
    }
}

@Composable
private fun PanelHeader(title: String, subtitle: String, actionLabel: String, palette: ThemePalette, onAction: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            IconText(title, fontSize = 16.sp, fontWeight = FontWeight.ExtraBold, color = palette.textMain)
            Text(subtitle, fontSize = 11.sp, color = palette.textMuted)
        }
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(palette.accent)
                .clickable { onAction() }
                .padding(horizontal = 14.dp, vertical = 7.dp)
        ) {
            Text(actionLabel, fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, color = Color.White)
        }
    }
}

// ============================================================================
// 3. 系統與質感主題設定（對應網頁版 #settings-modal）
// ============================================================================

@Composable
fun SettingsSheet(
    prefs: AppPreferences,
    palette: ThemePalette,
    onUpdate: (AppPreferences) -> Unit,
    onExportBackup: () -> Unit,
    onImportBackup: () -> Unit,
    /** 自動備份：目前的資料、還原選到的備份檔 */
    snapshot: () -> PersistSnapshot,
    onRestoreBackup: (android.net.Uri) -> Unit,
    /** 前一晚提醒：現在檢查一次，回傳有沒有發出通知 */
    onTestEveningGuard: suspend () -> Boolean = { false },
    onDismiss: () -> Unit
) {
    var hexTarget by remember { mutableStateOf<String?>(null) } // "accent" / "cell"
    val settingsScope = androidx.compose.runtime.rememberCoroutineScope()
    var eveningResult by remember { mutableStateOf<String?>(null) }
    var eveningChecking by remember { mutableStateOf(false) }

    BottomPanel(palette = palette, onDismiss = onDismiss) {
        TopToastHost(palette) // 設定頁蓋住主畫面的提示，這裡也要顯示（備份完成、還原後的「復原」）
        PanelHeader(tr("⚙️ 系統與質感主題設定"), tr("莫蘭迪低眩光色盤、日曆習慣、防賴床與資料備份"), tr("完成"), palette, onDismiss)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // ---- 視覺外觀 ----
            SectionCard(tr("🎨 視覺外觀與莫蘭迪低眩光主題"), palette, trailing = tr("即時套用")) {
                Text(tr("色彩外觀模式"), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = palette.textMuted)
                SegmentedPicker(
                    listOf("light" to tr("☀️ 淺色護眼"), "dark" to tr("🌙 深色質感"), "system" to tr("📱 跟隨系統")),
                    prefs.colorMode, palette
                ) { onUpdate(prefs.copy(colorMode = it)) }

                Text(tr("對比度等級"), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = palette.textMuted)
                SegmentedPicker(
                    listOf("soft" to tr("柔和低眩光"), "standard" to tr("標準均衡"), "high" to tr("清晰高對比")),
                    prefs.contrast, palette
                ) { onUpdate(prefs.copy(contrast = it)) }

                Text(tr("背景基底風格"), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = palette.textMuted)
                val surfaces = listOf("tinted" to tr("霧面主題微醺"), "graphite" to tr("純淨石墨灰"), "warm" to tr("暖沙燕麥紙感"), "crisp" to tr("極簡高對比"))
                surfaces.chunked(2).forEach { rowItems ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        rowItems.forEach { (id, label) ->
                            val active = prefs.surfaceStyle == id
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(if (active) palette.accent.copy(alpha = 0.18f) else palette.bgCard)
                                    .border(if (active) 2.dp else 1.dp, if (active) palette.accent else palette.borderColor, RoundedCornerShape(12.dp))
                                    .clickable { onUpdate(prefs.copy(surfaceStyle = id)) }
                                    .padding(horizontal = 10.dp, vertical = 10.dp)
                            ) {
                                Text(label, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = if (active) palette.accentText else palette.textMain)
                            }
                        }
                    }
                }

                val accentHex = prefs.customAccentHex.ifBlank { "#5B7C99" }
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(tr("強調主題色系（18 款莫蘭迪色盤 ＋ 色環自訂）"), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = palette.textMuted)
                    Text(swatchLabel(MORANDI_SWATCHES, accentHex), fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, color = palette.accentText)
                }
                SwatchGrid(
                    swatches = MORANDI_SWATCHES,
                    selectedHex = accentHex,
                    ringColor = Color.White,
                    palette = palette,
                    onPick = { onUpdate(prefs.copy(customAccentHex = it)) },
                    onCustom = { hexTarget = "accent" }
                )

                Spacer(Modifier.height(2.dp))
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(tr("日曆網格底色（12 款 ＋ 色環自訂，文字自動調整深淺）"), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = palette.textMuted)
                    Text(
                        if (prefs.customGridBgHex.isBlank()) tr("跟隨主題") else swatchLabel(CALENDAR_CELL_SWATCHES, prefs.customGridBgHex),
                        fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, color = palette.accentText
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val followTheme = prefs.customGridBgHex.isBlank()
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(if (followTheme) palette.accent else palette.bgCard)
                            .border(1.dp, palette.borderColor, RoundedCornerShape(50))
                            .clickable { onUpdate(prefs.copy(customGridBgHex = "")) }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(tr("跟隨主題"), fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, color = if (followTheme) Color.White else palette.textMain)
                    }
                }
                SwatchGrid(
                    swatches = CALENDAR_CELL_SWATCHES,
                    selectedHex = prefs.customGridBgHex,
                    ringColor = Color(0xFFFBBF24),
                    palette = palette,
                    onPick = { onUpdate(prefs.copy(customGridBgHex = it)) },
                    onCustom = { hexTarget = "cell" }
                )

                // 背景星星
                Spacer(Modifier.height(2.dp))
                ToggleRow(
                    tr("背景星星"),
                    tr("背景隨機散布小星星，會輕輕閃爍；關掉「介面過渡動畫」時星星不閃"),
                    prefs.backgroundStars, palette
                ) { onUpdate(prefs.copy(backgroundStars = it)) }
                if (prefs.backgroundStars) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(tr("星星數量"), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = palette.textMuted, modifier = Modifier.weight(1f))
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(palette.bgCard)
                                .border(1.dp, palette.borderColor, RoundedCornerShape(50))
                                .clickable { onUpdate(prefs.copy(starSeed = prefs.starSeed + 1)) }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Tabler.Sparkles, contentDescription = null, tint = palette.accentText, modifier = Modifier.size(13.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(tr("換一批"), fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, color = palette.textMain)
                        }
                    }
                    SegmentedPicker(
                        listOf("sparse" to tr("稀疏"), "normal" to tr("適中"), "dense" to tr("繁星")),
                        prefs.starDensity, palette
                    ) { onUpdate(prefs.copy(starDensity = it)) }
                }
            }

            // ---- 日曆與字級 ----
            SectionCard(tr("📅 語言、日曆與字體"), palette) {
                // 語言：兩種語言的名稱都用各自的文字顯示，切錯了也看得懂怎麼切回來
                val langContext = androidx.compose.ui.platform.LocalContext.current
                Text(tr("語言") + " · Language", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = palette.textMuted)
                SegmentedPicker(
                    listOf("system" to tr("跟隨系統"), "zh" to "繁體中文", "en" to "English"),
                    I18n.choice, palette
                ) { I18n.setChoice(langContext, it) }
                Text(tr("每週起始日"), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = palette.textMuted)
                SegmentedPicker(
                    listOf("sun" to tr("週日開始"), "mon" to tr("週一開始")),
                    if (prefs.weekStartsOnMonday) "mon" else "sun", palette
                ) { onUpdate(prefs.copy(weekStartsOnMonday = it == "mon")) }
                Text(tr("介面文字縮放"), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = palette.textMuted)
                SegmentedPicker(
                    listOf("normal" to tr("標準字級"), "large" to tr("舒適大字")),
                    if (prefs.fontScale > 1.04f) "large" else "normal", palette
                ) { onUpdate(prefs.copy(fontScale = if (it == "large") 1.1f else 1.0f)) }
            }

            // ---- 動態效果 ----
            SectionCard(tr("✨ 介面動態效果"), palette, trailing = tr("即時套用")) {
                ToggleRow(
                    tr("介面過渡動畫"),
                    tr("彈窗滑入滑出、選單展開、提示氣泡、班別套用回彈"),
                    prefs.animationsEnabled, palette
                ) { onUpdate(prefs.copy(animationsEnabled = it)) }
                Text(tr("動畫速度"), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = palette.textMuted)
                Box(Modifier.graphicsLayer { alpha = if (prefs.animationsEnabled) 1f else 0.4f }) {
                    SegmentedPicker(
                        listOf("fast" to tr("輕快"), "normal" to tr("標準"), "slow" to tr("舒緩")),
                        prefs.animationSpeed, palette
                    ) { if (prefs.animationsEnabled) onUpdate(prefs.copy(animationSpeed = it)) }
                }
            }

            // ---- 響鈴規則（提前幾分鐘改在各班別模板設定） ----
            SectionCard(tr("☁️ 今日氣溫日報"), palette) {
                Text(tr("往上滑關掉鬧鐘後，顯示並播報今天的氣溫、降雨與穿衣提醒"), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = palette.textMuted)
                SegmentedPicker(
                    listOf("off" to tr("不播報"), "wake" to tr("起床鬧鐘"), "all" to tr("所有鬧鐘")),
                    prefs.briefingMode, palette
                ) { onUpdate(prefs.copy(briefingMode = it)) }
                if (prefs.briefingMode != "off") {
                    ToggleRow(tr("語音播報"), tr("用手機內建的語音念出來，音量跟著鬧鐘音量"), prefs.briefingVoice, palette) {
                        onUpdate(prefs.copy(briefingVoice = it))
                    }
                    val ctx = androidx.compose.ui.platform.LocalContext.current
                    WebButton(tr("預覽日報"), palette, filled = false, icon = Tabler.Volume, fontSize = 12.sp, vertical = 8.dp) {
                        WeatherRepo.load(ctx.applicationContext)
                        if (WeatherRepo.place == null) AppToast.show(tr("請先到「工具 › 天氣」選擇地區")) else AlarmRingingActivity.preview(ctx, prefs.briefingVoice)
                    }
                }
            }

            SectionCard(tr("🔔 響鈴與防賴床"), palette) {
                Text(tr("貪睡次數上限（用完後就不能再按貪睡）"), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = palette.textMuted)
                SegmentedPicker(
                    listOf("0" to tr("禁止"), "1" to tr("1 次"), "2" to tr("2 次"), "3" to tr("3 次")),
                    prefs.maxSnoozeCount.toString(), palette
                ) { onUpdate(prefs.copy(maxSnoozeCount = it.toInt())) }
                ToggleRow(tr("第二段「出門倒數」禁止貪睡"), tr("確保準時踏出家門，不因貪睡遲到"), prefs.noSnoozeOnLeave, palette) {
                    onUpdate(prefs.copy(noSnoozeOnLeave = it))
                }
                Text(tr("清醒確認（關掉起床鬧鐘後，過幾分鐘問你醒了沒）"), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = palette.textMuted)
                SegmentedPicker(
                    WakeCheck.MINUTES.map { it.toString() to if (it == 0) tr("不確認") else tr("{0} 分鐘", it) },
                    prefs.wakeCheckMinutes.toString(), palette
                ) { onUpdate(prefs.copy(wakeCheckMinutes = it.toInt())) }
                if (prefs.wakeCheckMinutes > 0) {
                    Text(
                        tr("時間到會跳通知，2 分鐘內沒按「我醒了」就再響一次，最多 {0} 次。關掉出門倒數鬧鐘也算醒了。", WakeCheck.MAX_ROUNDS),
                        fontSize = 10.sp, color = palette.textMuted
                    )
                }
                Text(tr("關閉起床鬧鐘的方式"), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = palette.textMuted)
                SegmentedPicker(
                    listOf("0" to tr("往上滑"), "1" to tr("再答簡單題"), "2" to tr("再答進階題")),
                    prefs.wakeChallenge.toString(), palette
                ) { onUpdate(prefs.copy(wakeChallenge = it.toInt())) }
                SunriseSetting(prefs, palette, onUpdate)
                ToggleRow(tr("漸進式音量增強（由小到大喚醒）"), tr("響鈴前 12 秒平滑提升音量，避免驚嚇"), prefs.fadeInVolume, palette) {
                    onUpdate(prefs.copy(fadeInVolume = it))
                }
                ToggleRow(tr("休假日／國定假日鬧鐘防呆偵測"), tr("自動偵測隔日休假卻忘記關閉的上班鬧鐘"), prefs.autoHolidaySafeguard, palette) {
                    onUpdate(prefs.copy(autoHolidaySafeguard = it))
                }
                ToggleRow(
                    tr("前一晚自動提醒"),
                    tr("每天晚上檢查明天，有忘了關的上班鬧鐘才發通知，不用打開 App"),
                    prefs.eveningGuard, palette
                ) { onUpdate(prefs.copy(eveningGuard = it)) }
                if (prefs.eveningGuard) {
                    Text(tr("提醒時間"), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = palette.textMuted)
                    SegmentedPicker(
                        listOf("20:00", "21:00", "22:00", "23:00").map { it to it },
                        prefs.eveningGuardTime, palette
                    ) { onUpdate(prefs.copy(eveningGuardTime = it)) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        WebButton(
                            if (eveningChecking) tr("檢查中…") else tr("現在檢查一次"), palette,
                            filled = false, icon = Tabler.Bell, fontSize = 12.sp, vertical = 8.dp, enabled = !eveningChecking
                        ) {
                            eveningChecking = true
                            eveningResult = null
                            settingsScope.launch {
                                val posted = runCatching { onTestEveningGuard() }.getOrDefault(false)
                                eveningResult = if (posted) tr("已發出通知，下拉通知列看看") else tr("明天沒有要提醒的事")
                                eveningChecking = false
                            }
                        }
                        eveningResult?.let {
                            Spacer(Modifier.width(10.dp))
                            Text(it, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = palette.textMuted, modifier = Modifier.weight(1f))
                        }
                    }
                }
            }

            // ---- 備份 ----
            SectionCard(tr("🗄️ 資料備份與還原"), palette) {
                AutoBackupSection(prefs, palette, onUpdate, snapshot, onRestoreBackup)
                androidx.compose.material3.HorizontalDivider(color = palette.borderColor)
                Text(tr("手動匯出或還原（換手機、給別人）"), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = palette.textMuted)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(palette.accent)
                            .clickable { onExportBackup() }
                            .padding(vertical = 11.dp),
                        contentAlignment = Alignment.Center
                    ) { IconText(tr("⬇️ 匯出備份檔 (.json)"), fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.White) }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(palette.bgCard)
                            .border(1.dp, palette.borderColor, RoundedCornerShape(12.dp))
                            .clickable { onImportBackup() }
                            .padding(vertical = 11.dp),
                        contentAlignment = Alignment.Center
                    ) { IconText(tr("⬆️ 還原備份檔"), fontSize = 12.sp, fontWeight = FontWeight.Bold, color = palette.textMain) }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    // 退場動畫期間 hexTarget 已是 null，用最後一次的值撐住內容
    var lastHexTarget by remember { mutableStateOf("accent") }
    hexTarget?.let { lastHexTarget = it }
    MotionHost(hexTarget != null) {
        val target = lastHexTarget
        ColorWheelDialog(
            title = if (target == "accent") tr("自訂強調色") else tr("自訂日曆底色"),
            initialHex = if (target == "accent") prefs.customAccentHex.ifBlank { "#5B7C99" } else prefs.customGridBgHex.ifBlank { "#131A2A" },
            forCalendarCell = target != "accent",
            palette = palette,
            onConfirm = { hex ->
                onUpdate(if (target == "accent") prefs.copy(customAccentHex = hex) else prefs.copy(customGridBgHex = hex))
                hexTarget = null
            },
            onDismiss = { hexTarget = null }
        )
    }
}

/**
 * 色盤：預設色＋（自訂的顏色）＋色環按鈕，每列放得下幾個就放幾個。
 * 選的顏色不在預設裡時，色環按鈕前面會多一個圓點顯示目前的自訂色。
 */
@Composable
private fun SwatchGrid(
    swatches: List<NamedSwatch>,
    selectedHex: String,
    ringColor: Color,
    palette: ThemePalette,
    onPick: (String) -> Unit,
    onCustom: () -> Unit
) {
    val custom = selectedHex.takeIf { h -> h.isNotBlank() && swatches.none { it.hex.equals(h, ignoreCase = true) } }
    // null = 色環按鈕
    val items: List<String?> = swatches.map { it.hex } + listOfNotNull(custom) + listOf(null)
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
        val slot = 34.dp
        val gap = 6.dp
        val perRow = ((maxWidth + gap) / (slot + gap)).toInt().coerceAtLeast(4)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items.chunked(perRow).forEach { rowItems ->
                Row(horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.CenterVertically) {
                    rowItems.forEach { hex ->
                        Box(Modifier.size(slot), contentAlignment = Alignment.Center) {
                            if (hex == null) ColorWheelButton(30.dp, onCustom)
                            else SwatchDot(hex, hex.equals(selectedHex, ignoreCase = true), ringColor) { onPick(hex) }
                        }
                    }
                }
            }
        }
    }
}

// ============================================================================
// 4. 關於應用（對應網頁版 #about-app-modal）與更新日誌
// ============================================================================

data class ChangelogEntry(val version: String, val date: String, val highlights: List<String>)

val APP_CHANGELOG get() = listOf(
    ChangelogEntry(
        "v2.8.0", "2026.11.30", listOf(
            tr("清醒確認：關掉起床鬧鐘後會問「你醒了嗎？」，沒回應就再響；也可以設定答對算術題才能關"),
            tr("起床燈：起床鬧鐘響之前，手電筒從最暗慢慢變到最亮"),
            tr("自動備份：每天或每週自動存到手機「下載」資料夾，也能另外存一份到 Google 雲端硬碟；還原後可以復原"),
            tr("複製上個月的班表：對齊星期或日期，先預覽再套用；整月班表可以存成圖片分享"),
            tr("Google 日曆：在班表看到自己的 Google 行程，也能一鍵把班表寫到 Google 日曆"),
            tr("今日氣溫日報：關掉鬧鐘後顯示並念出今天的氣溫、降雨與穿衣提醒"),
            tr("左右滑動全面翻新：月曆、分頁、週視圖、日視圖都跟著手指走，可以中途拖回"),
            tr("修正響鈴畫面往上滑有時關不掉")
        )
    ),
    ChangelogEntry("v2.7.1", "2026.11.25", listOf(tr("App 內更新：直接下載新版、驗證簽章後交給系統安裝"))),
    ChangelogEntry("v2.7.0", "2026.11.25", listOf(tr("天氣特報顯示完整內容，月曆上方也看得到；點年月可以直接選月份；全新的搜尋"))),
    ChangelogEntry(
        "v2.6.5", "2026.11.24", listOf(
            tr("App 開著時螢幕一直維持 120Hz，不再自動降頻"),
            tr("修正過場動畫開頭頓一下、看起來像撕裂的問題"),
            tr("背景星星恢復一直閃爍")
        )
    ),
    ChangelogEntry(
        "v2.6.0", "2026.11.24", listOf(
            tr("桌面小工具一次四種：2×2、4×2、兩週 5×2、整月 5×5，兩週和整月可以翻頁；過了午夜自動換到新的一天"),
            tr("主題色與日曆底色增加到 18 種與 12 種，自訂顏色改用色環調色盤；背景可以開啟會閃爍的小星星"),
            tr("鬧鐘可靠度檢查支援各品牌手機，依品牌直接打開背景執行設定並附教學"),
            tr("更順暢：支援 120Hz 高更新率，月曆、分頁切換、碼錶都更順；閒置時不再重畫，更省電")
        )
    ),
    ChangelogEntry(
        "v2.5.0", "2026.11.23", listOf(
            tr("國定假日：內建 2026–2027 官方行事曆，日曆標紅字；可選「照班表上班」或「見紅就休」，假日永遠不會自己改班表或關鬧鐘"),
            tr("休假日鬧鐘防呆改成逐項勾選、寫出原因、可以復原；大夜班前一晚的起床鬧鐘不會再被誤關"),
            tr("前一晚自動提醒：每晚檢查明天，有忘了關的上班鬧鐘才通知，通知上就能暫停或保留"),
            tr("新的「工具」分頁：天氣、碼錶、計時、桌面小工具；響鈴畫面往上滑就能關閉，鬧鐘列表顯示多久後響")
        )
    ),
    ChangelogEntry(
        "v2.0.4", "2026.11.21", listOf(
            tr("鈴聲音量統一：11 首在手機喇叭上聽起來一樣大聲，同一首也不再忽大忽小"),
            tr("響鈴改成從幾乎無聲開始，12 秒平順變大；試聽也會淡入"),
            tr("匯入備份檔與音樂更安全：先完整檢查再套用，失敗時資料不動，也會擋掉不安全的檔案連結")
        )
    ),
    ChangelogEntry(
        "v2.0.3", "2026.11.21", listOf(
            tr("內建鈴聲換成 11 首授權明確的柔和音樂（鋼琴、木吉他、八音盒），可無縫循環、音量一致"),
            tr("共享更安全：邀請碼改成 8 碼、可以看到並移除訂閱你的人、可以更換邀請碼；新帳號預設不共享"),
            tr("AI 快速排班加上每日次數與長度限制、會再檢查 AI 排出的日期，也可以回報不當的 AI 回覆")
        )
    ),
    ChangelogEntry(
        "v2.0.2", "2026.11.20", listOf(
            tr("自動檢查更新：打開 App 時（一天一次）會比對 GitHub 上的最新版本，有新版就顯示更新內容，可以直接下載或略過"),
            tr("「立即檢查更新」改成真的連線檢查；側邊欄有新版時會顯示「有新版本」")
        )
    ),
    ChangelogEntry(
        "v2.0.1", "2026.11.20", listOf(
            tr("修正 AI快速排班的語音輸入：沒有下載離線語音包的手機會顯示「無法使用語音搜尋功能」")
        )
    ),
    ChangelogEntry(
        "v2.0.0", "2026.11.20", listOf(
            tr("AI快速排班：用聊的、用說的，或拍一張班表照片，Gemini 幫你排好整個月（登入 Google 即可使用，不用設定金鑰）"),
            tr("沒登入也能用：手機上就能看懂「21 到 25 號早班」「下週一三五晚班」這類說法"),
            tr("天氣分頁：結合班表的通勤天氣、帶傘提醒、24 小時與 7 天預報、天氣特報"),
            tr("支援英文介面：設定裡可切換「跟隨系統／繁體中文／English」"),
            tr("全新日曆格子：每格顯示班別與天氣小圖示"),
            tr("兩段鬧鐘清單、班別模板、桌面小工具頁面全面改版，時間改用滾輪選擇"),
            tr("修正桌面小工具「載入時出現問題」")
        )
    ),
    ChangelogEntry(
        "v1.0.0", "2026.11.19", listOf(
            tr("Android 原生版首次發佈（Kotlin + Jetpack Compose）"),
            tr("原生鬧鐘引擎：鎖屏、App 關閉、重開機後都會準時響鈴，貪睡與出門倒數分開設定"),
            tr("11 首授權明確的柔和鈴聲，支援匯入手機音訊與試響"),
            tr("跟手月曆：左右拖曳即時預覽上／下個月，拖曳空白處切換 5 大分頁"),
            tr("日期上方浮動「編輯排班」膠囊與完整開關動畫，可調整動畫速度或關閉"),
            tr("桌面小工具：顯示今日班表與下一個鬧鐘"),
            tr("共享帳號：Google 登入產生邀請碼，訂閱家人或伴侶的唯讀班表（私人備註、圖片與鬧鐘不會上傳）"),
            tr("色彩模式、對比度、背景風格與 9 款莫蘭迪色盤，所有組合都通過文字對比檢查")
        )
    )
)

@Composable
fun ChangelogDialog(palette: ThemePalette, onExportLogs: () -> Unit, onDismiss: () -> Unit) {
    MotionAlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.bgCard,
        title = {
            Column {
                Text("Reverie Alarm $APP_VERSION", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = palette.accentText, fontWeight = FontWeight.ExtraBold)
                Text(tr("版本更新日誌"), fontWeight = FontWeight.ExtraBold, color = palette.textMain, fontSize = 15.sp)
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                APP_CHANGELOG.forEachIndexed { idx, rel ->
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = palette.bgElevated,
                        border = BorderStroke(if (idx == 0) 2.dp else 1.dp, if (idx == 0) palette.accent else palette.borderColor)
                    ) {
                        Column(Modifier.padding(12.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(
                                    rel.version + if (idx == 0) tr("  最新穩定版") else "",
                                    fontSize = 12.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace, color = palette.accent
                                )
                                Text(rel.date, fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = palette.textMuted)
                            }
                            rel.highlights.forEach { h ->
                                Text("• $h", fontSize = 11.sp, color = palette.textMain)
                            }
                        }
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = onExportLogs) { Text(tr("匯出日誌"), color = palette.textMain) } },
        confirmButton = { TextButton(onClick = onDismiss) { Text(tr("我知道了"), color = palette.accentText, fontWeight = FontWeight.Bold) } }
    )
}

@Composable
fun AboutAppSheet(
    prefs: AppPreferences,
    palette: ThemePalette,
    onToggleAutoCheck: (Boolean) -> Unit,
    onOpenChangelog: () -> Unit,
    onExportLogs: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val updateScope = androidx.compose.runtime.rememberCoroutineScope()
    // 檢查結果直接寫在按鈕下面（面板是獨立視窗，提示氣泡會被蓋住）
    var updateResult by remember { mutableStateOf<String?>(null) }
    BottomPanel(palette = palette, heightFraction = 0.82f, onDismiss = onDismiss) {
        PanelHeader(tr("ℹ️ 關於 Reverie Alarm 應用"), tr("版本資訊、自動檢查更新與日誌紀錄"), tr("關閉"), palette, onDismiss)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = palette.bgElevated,
                border = BorderStroke(1.dp, palette.borderColor),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppLogo(size = 56.dp, corner = 20.dp)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Reverie Alarm", fontSize = 16.sp, fontWeight = FontWeight.Black, color = palette.textMain)
                        Text(APP_VERSION, fontSize = 11.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.ExtraBold, color = palette.accentText)
                    }
                    Text(tr("輪班通勤排程・兩段式強效防遲到鬧鐘日曆"), fontSize = 12.sp, color = palette.textMuted)
                    Text(tr("正式穩定版 (Stable) · 建置日期：{0}", APP_BUILD_DATE), fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = palette.textMuted)
                }
            }

            SectionCard(tr("✨ 版本更新與檢查設定"), palette) {
                ToggleRow(tr("啟動時自動檢查更新"), tr("每次開啟應用時自動比對最新正式穩定版"), prefs.autoCheckUpdate, palette, onToggleAutoCheck)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(palette.bgCard)
                        .border(1.dp, palette.borderColor, RoundedCornerShape(12.dp))
                        .clickable { onOpenChangelog() }
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        IconText(tr("📋 更新日誌"), fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, color = palette.textMain)
                        Text(tr("點擊查看 Reverie Alarm 各版本功能更新內容"), fontSize = 10.sp, color = palette.textMuted)
                    }
                    Text(tr("查看 ›"), fontSize = 12.sp, fontWeight = FontWeight.Bold, color = palette.accentText)
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(palette.bgCard)
                        .border(1.dp, palette.borderColor, RoundedCornerShape(12.dp))
                        .clickable { onExportLogs() }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) { IconText(tr("⬇️ 匯出日誌（.txt）"), fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, color = palette.accentText) }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(palette.accent)
                        .clickable(enabled = !UpdateChecker.checking) {
                            updateScope.launch {
                                updateResult = null
                                updateResult = when (UpdateChecker.checkNow(context)) {
                                    false -> tr("✅ 目前已是最新穩定版（{0}）", APP_VERSION)
                                    null -> tr("⚠️ 無法檢查更新，請確認網路連線")
                                    true -> null // 跳出「有新版本」視窗
                                }
                            }
                        }
                        .padding(vertical = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    IconText(
                        if (UpdateChecker.checking) tr("檢查中…") else tr("🔄 立即檢查更新（目前 {0} 穩定版）", APP_VERSION),
                        fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, color = Color.White
                    )
                }
                updateResult?.let {
                    IconText(it, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = palette.textMuted, modifier = Modifier.align(Alignment.CenterHorizontally))
                }
            }

            // CC BY 4.0 要求在 App 內標註作者、授權與是否修改過
            val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
            SectionCard(tr("🎵 鈴聲音樂致謝"), palette) {
                BuiltInRingtones.CREDITS.forEach { c ->
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(palette.bgCard)
                            .border(1.dp, palette.borderColor, RoundedCornerShape(12.dp))
                            .clickable { runCatching { uriHandler.openUri(c.url) } }
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(tr(c.toneName), fontSize = 12.sp, fontWeight = FontWeight.ExtraBold, color = palette.textMain)
                        Text("\"${c.title}\" by ${c.author}, ${c.license}", fontSize = 11.sp, color = palette.textMain)
                        Text(c.url, fontSize = 10.sp, color = palette.accentText)
                    }
                }
                Text(
                    tr("以上曲目依 CC BY 4.0 授權使用，已剪輯成循環片段並調整音量。其他內建鈴聲為 CC0（公眾領域）。"),
                    fontSize = 10.sp, color = palette.textMuted, lineHeight = 15.sp
                )
                Text(
                    BuiltInRingtones.CC_BY_URL, fontSize = 10.sp, color = palette.accentText,
                    modifier = Modifier.clickable { runCatching { uriHandler.openUri(BuiltInRingtones.CC_BY_URL) } }
                )
            }
        }
    }
}

// 休假日鬧鐘防呆提醒：改成逐項勾選的 HolidayGuardDialog（HolidayScreens.kt）
