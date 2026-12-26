package com.shunti.japaneseime

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import kotlin.math.roundToInt

/**
 * キーボードのテーマ。番号 0〜2 は端末に合わせる・ライト・ダーク (HarmonyOS 版と同じ)。
 * 3 以降は追加した 6 色のテーマ (Sweet IME のカスタムと同じ配色)。
 * テーマは色の表 (Map<String, Int>) のままで、キーボードの各 View はこれまでどおり theme["accent"] などを読む。
 */
object Themes {
    const val FOLLOW = 0   // 端末に合わせる
    const val LIGHT = 1
    const val DARK = 2
    const val NEON_GREEN = 3
    const val MONO = 4
    const val OCEAN_BLUE = 5
    const val FOREST = 6
    const val AMBER = 7
    const val ASH_LIGHT = 8

    /** 設定に並べる順の名前 (Settings.theme の値はこの並びの番号) */
    val LABELS = listOf(
        "端末に合わせる", "ライト", "ダーク",
        "ネオングリーン", "モノクロ (OLED黒)", "オーシャンブルー", "フォレスト", "アンバー", "アッシュライト",
    )

    private val WHITE = 0xFFFFFFFF.toInt()
    private val BLACK = 0xFF000000.toInt()

    // 7 色 (背景, キー, 記号キー, 押したキー, 字, 薄い字, アクセント) は Sweet IME のカスタムと同値
    private val NEON_GREEN_COLORS = palette(true, 0xFF0A0D0B.toInt(), 0xFF161C18.toInt(), 0xFF1F2B22.toInt(), 0xFF2C4230.toInt(), 0xFFEEF5EF.toInt(), 0xFF87A68D.toInt(), 0xFF76FF03.toInt())
    private val MONO_COLORS = palette(true, 0xFF000000.toInt(), 0xFF141414.toInt(), 0xFF242424.toInt(), 0xFF383838.toInt(), 0xFFFFFFFF.toInt(), 0xFF9E9E9E.toInt(), 0xFFE0E0E0.toInt())
    private val OCEAN_BLUE_COLORS = palette(false, 0xFFEAF4FC.toInt(), 0xFFFFFFFF.toInt(), 0xFFC7E2F5.toInt(), 0xFFA8D3F0.toInt(), 0xFF183247.toInt(), 0xFF5C7C96.toInt(), 0xFF1976D2.toInt())
    private val FOREST_COLORS = palette(true, 0xFF132018.toInt(), 0xFF203328.toInt(), 0xFF2A4234.toInt(), 0xFF3A5A47.toInt(), 0xFFF2F0E6.toInt(), 0xFF9CB3A4.toInt(), 0xFF81C784.toInt())
    private val AMBER_COLORS = palette(true, 0xFF1F1712.toInt(), 0xFF30241C.toInt(), 0xFF423125.toInt(), 0xFF594232.toInt(), 0xFFF7EEE5.toInt(), 0xFFB89F8B.toInt(), 0xFFFF9800.toInt())
    private val ASH_LIGHT_COLORS = palette(false, 0xFFEDF0F3.toInt(), 0xFFFFFFFF.toInt(), 0xFFD8DFE6.toInt(), 0xFFC2CCD6.toInt(), 0xFF222933.toInt(), 0xFF677485.toInt(), 0xFF3B6EA5.toInt())

    fun label(setting: Int): String = LABELS.getOrElse(setting) { LABELS[FOLLOW] }

    /** 端末のダークモード (設定とは関係なく、端末の今の見た目) */
    fun systemDark(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /** 設定の番号のテーマがダークか (ナビゲーションバーの字の色・画面を作り直すかの判定に使う) */
    fun isDark(context: Context, setting: Int): Boolean = when (setting) {
        LIGHT, OCEAN_BLUE, ASH_LIGHT -> false
        DARK, NEON_GREEN, MONO, FOREST, AMBER -> true
        else -> systemDark(context)
    }

    /** 設定の番号の色の表。0〜2 は Tables の LIGHT_THEME / DARK_THEME (hmos_tables.json) */
    fun of(tables: Tables, setting: Int, systemDark: Boolean): Map<String, Int> = when (setting) {
        LIGHT -> tables.LIGHT_THEME
        DARK -> tables.DARK_THEME
        NEON_GREEN -> NEON_GREEN_COLORS
        MONO -> MONO_COLORS
        OCEAN_BLUE -> OCEAN_BLUE_COLORS
        FOREST -> FOREST_COLORS
        AMBER -> AMBER_COLORS
        ASH_LIGHT -> ASH_LIGHT_COLORS
        else -> if (systemDark) tables.DARK_THEME else tables.LIGHT_THEME
    }

    /**
     * 7 色 (ダークか, 背景, キー, 記号キー, 押したキー, 字, 薄い字, アクセント) から色の表を作る。
     * 7 色に無いもの (候補の帯・強いアクセント・影・消す色) は 7 色から作る (Sweet IME の palette と同じ考え方)
     */
    private fun palette(dark: Boolean, background: Int, key: Int, specialKey: Int, pressed: Int, text: Int, subText: Int, accent: Int): Map<String, Int> = mapOf(
        "panelBg" to background,
        "previewBg" to key,
        "keyBg" to key,
        "candidateBg" to blend(background, key, 0.5f),
        "specialBg" to specialKey,
        "funcBg" to specialKey,
        "cardBg" to key,
        "accent" to accent,
        "accentSoft" to pressed,
        "accentStrong" to (if (dark) blend(accent, WHITE, 0.18f) else blend(accent, BLACK, 0.15f)),
        "textPrimary" to text,
        "textSecondary" to subText,
        "onAccent" to (if (dark) background else WHITE),
        "divider" to blend(background, text, 0.15f),
        "shadowColor" to (if (dark) 0x80000000.toInt() else 0x26000000),
        "deleteRed" to (if (dark) 0xFFD94838.toInt() else 0xFFE84026.toInt()),
    )

    /** 2 色を混ぜる。f は b の割合 (0 で a、1 で b) */
    private fun blend(a: Int, b: Int, f: Float): Int = Color.rgb(
        (Color.red(a) + (Color.red(b) - Color.red(a)) * f).roundToInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * f).roundToInt(),
        (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * f).roundToInt(),
    )
}
