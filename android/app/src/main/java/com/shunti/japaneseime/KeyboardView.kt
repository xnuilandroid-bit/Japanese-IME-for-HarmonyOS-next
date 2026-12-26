package com.shunti.japaneseime

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import kotlin.math.abs

/**
 * フリックのキーボード (HarmonyOS 版の FlickKeyboardView / AlphabetFlickKeyboardView / NumericPadView を 1 つに)。
 * 5 列 × 4 段: 左の列 [取消, ◀, 記号, あA]、中央の 3 列はフリックのキー (表は Tables)、右の列 [⌫, ▶, 空白, 確定]。
 * 描画も当たり判定も自前 (部品を使わない。軽さ優先)。
 */
@SuppressLint("ViewConstructor")
class KeyboardView(
    context: Context,
    private val h: InputHandler,
    private val tables: Tables,
    private val haptic: () -> Unit,
    private val special: (String) -> Unit,   // 長押しの操作 ("onehand-left" / "onehand-right")
) : View(context) {

    var theme: Map<String, Int> = tables.LIGHT_THEME
        set(v) { field = v; applyTheme(); invalidate() }

    private val dp = resources.displayMetrics.density
    private val threshold = 20 * dp
    var rowH = 56 * dp
    var hints = true   // フリックの上下左右の小さい字を出すか (設定)

    private val bg = Paint()
    private val keyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val big = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; typeface = JpFont.get(context) }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; typeface = JpFont.get(context) }
    private val hint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; typeface = JpFont.get(context) }
    private val rect = RectF()

    // 丸いフリックガイド (押しているキーの上に浮かぶ円。テーマの色に従う)
    private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    /** ガイドの座標 (0, 0 を中心) で作る。テーマの色が変わったときだけ作り直す */
    private var guideShadowShader: Shader? = null
    private var guideDiscShader: Shader? = null
    private var guideBadgeShadowShader: Shader? = null
    private var guideBadgeShader: Shader? = null
    private var guideShadersReady = false
    private var guideShadersDark = false
    private var guideShadersBackground = 0
    private var guideShadersKey = 0
    private var guideShadersPreview = 0
    private var guideShadersAccent = 0
    /** 上下左右の字が乗る所の円の色。字の色はこれに対して読める色にする */
    private var guideDiscMid = 0

    /** 丸いフリックガイドを候補の帯より上に描く重ね (KkcIme が root の最前面に置く) */
    var guideOverlay: FlickGuideOverlayView? = null

    // 押しているキー (行, 列)。列は 0..4 (0 と 4 が左右の機能キー)
    private var activeRow = -1
    private var activeCol = -1
    private var activeId = -1   // 押しているキーの指
    private var startX = 0f
    private var startY = 0f
    private var flickDir = 0   // 0 タップ, 1 左, 2 上, 3 右, 4 下
    private var lastAlpha = ""  // 英字: 最後に打った小文字 (a/A キーで大文字にする)

    // 削除キー (⌫) の ATOK 風 2 段階削除フリック。0 中央 (Backspace)、左 1 段 = 行頭削除、左 2 段 = 左全削除、
    // 上 1 段 = Delete (右 1 文字)、上 2 段 = 右全削除。指を離したときに実行する
    private var deleteStage = DEL_CENTER
    private var deleteRepeating = false   // 長押しの連続削除が始まった

    // 削除フリックのガイド (チップと操作名ラベル) を描く筆
    private val delChipBg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val delChipBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val delChipText = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; typeface = JpFont.get(context) }
    private val delLabelBg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val delLabelShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x55000000 }
    private val delLabelBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val delLabelText = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; typeface = JpFont.get(context); isFakeBoldText = true }
    private val delRect = RectF()
    private val delRectShadow = RectF()

    private val timers = Handler(Looper.getMainLooper())
    private var repeating: Runnable? = null

    init {
        applyTheme()
    }

    private fun applyTheme() {
        bg.color = theme.getValue("panelBg")
        big.color = theme.getValue("textPrimary")
        small.color = theme.getValue("textPrimary")
        big.textSize = 22 * dp
        small.textSize = 13 * dp
        hint.textSize = 10 * dp
        guideShadersReady = false   // テーマが変わったらガイドの色も作り直す
    }

    private fun grid(): List<List<Tables.FlickKey>> = when {
        h.subMode == InputHandler.SubMode.NUMERIC -> tables.NUM_FLICK_GRID
        h.inputMode == InputHandler.InputMode.ALPHANUMERIC -> tables.ALPHA_GRID
        else -> tables.FLICK_GRID
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), (rowH * 4 + 8 * dp).toInt())
    }

    private fun colW() = width / 5f

    // ---------------------------------------------------------------- 表示
    private fun sideLabel(row: Int, col: Int): String = if (col == 0) when (row) {
        0 -> "取消"
        1 -> "◀"
        2 -> "記号"
        else -> when {
            // 数字パッドに回さない設定なら 1 は書かない (ユーザー 2026-10-14)
            h.subMode == InputHandler.SubMode.NUMERIC -> "1あA"
            h.inputMode == InputHandler.InputMode.ALPHANUMERIC -> if (h.settings.numericPad) "A1あ" else "Aあ"
            else -> if (h.settings.numericPad) "あA1" else "あA"
        }
    } else when (row) {
        0 -> "⌫"
        1 -> "▶"
        2 -> h.spaceLabel("空白")
        else -> h.enterLabel()
    }

    /** 英数モードの句読点キーは半角 (HarmonyOS 版 jpToAsciiPunct) */
    private fun punct(s: String) = if (h.inputMode == InputHandler.InputMode.ALPHANUMERIC) ASCII_PUNCT[s] ?: s else s

    private fun keyText(key: Tables.FlickKey, dir: Int): String = when (key.special) {
        "punct" -> punct(key.at(dir))
        "case" -> "a/A"
        else -> key.at(dir)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bg)
        val g = grid()
        val w = colW()
        val k = fitScale(w - 6 * dp, rowH - 6 * dp, 66 * dp, 61 * dp)   // 基準は幅 360dp・高さ 100% のキー
        big.textSize = 22 * dp * k
        small.textSize = 13 * dp * k
        hint.textSize = 10 * dp * k
        for (r in 0 until 4) for (c in 0 until 5) {
            rect.set(c * w + 3 * dp, 4 * dp + r * rowH + 3 * dp, (c + 1) * w - 3 * dp, 4 * dp + (r + 1) * rowH - 3 * dp)
            val active = r == activeRow && c == activeCol
            val side = c == 0 || c == 4
            val key = if (side) null else g.getOrNull(r)?.getOrNull(c - 1)
            val special = side || key?.special == "dakuten" || key?.special == "case"
            keyPaint.color = theme.getValue(
                when {
                    active && !side -> "accentSoft"
                    active -> "funcBg"
                    c == 4 && r == 3 && h.inputState != InputHandler.InputState.IDLE -> "accent"
                    special -> "specialBg"
                    else -> "keyBg"
                },
            )
            canvas.drawRoundRect(rect, 8 * dp, 8 * dp, keyPaint)
            val cx = rect.centerX()
            val cy = rect.centerY()
            if (key == null) {
                val s = sideLabel(r, c)
                val p = if (s.length > 1 && s != "◀" && s != "▶") small else big
                p.color = theme.getValue(if (c == 4 && r == 3 && h.inputState != InputHandler.InputState.IDLE) "onAccent" else "textPrimary")
                canvas.drawText(s, cx, cy - (p.descent() + p.ascent()) / 2, p)
                continue
            }
            // 中央の字 (押している間はフリックの向きの字)
            val center = keyText(key, if (active) flickDir else 0)
            val p = if (center.length > 1) small else big
            p.color = theme.getValue("textPrimary")
            canvas.drawText(center, cx, cy - (p.descent() + p.ascent()) / 2, p)
            // 上下左右の小さいヒント
            if (key.special == "case" || (!hints && !active)) continue
            val dx = rect.width() * 0.34f
            val dy = rect.height() * 0.32f
            for (d in 1..4) {
                val s = when (d) {
                    1 -> key.left
                    2 -> key.up
                    3 -> key.right
                    else -> key.down
                } ?: continue
                hint.color = theme.getValue(if (active && flickDir == d) "accentStrong" else "textSecondary")
                val x = cx + when (d) { 1 -> -dx; 3 -> dx; else -> 0f }
                val y = cy + when (d) { 2 -> -dy; 4 -> dy; else -> 0f }
                canvas.drawText(if (key.special == "punct") punct(s) else s, x, y - (hint.descent() + hint.ascent()) / 2, hint)
            }
        }
        // 丸いフリックガイドはこの View の中ではなく、root の最前面の重ね (FlickGuideOverlayView) が描く。
        // ここで描くと自分の上端 (候補の帯との境目) でクリップされて円の上側が切れるため
    }

    /** いまフリックガイドを出す状態か (向きに字があるキーを押している) */
    val guideShown: Boolean get() = guideKey() != null

    /** 削除キー (右上の ⌫) を押している: ATOK 風 2 段階削除フリックのガイドを出す */
    val deleteGuideShown: Boolean get() = activeRow == 0 && activeCol == 4

    private fun guideKey(): Tables.FlickKey? {
        if (activeRow !in 0..3 || activeCol !in 1..3) return null
        val key = grid().getOrNull(activeRow)?.getOrNull(activeCol - 1) ?: return null
        return if (hasFlick(key)) key else null
    }

    /**
     * 丸いフリックガイドを、この KeyboardView の左上を (originX, originY) に置いた canvas に描く。
     * 重ね (FlickGuideOverlayView) の onDraw から呼ばれる
     */
    fun drawGuide(canvas: Canvas, originX: Float, originY: Float) {
        val key = guideKey() ?: return
        canvas.save()
        canvas.translate(originX, originY)
        drawFlickGuide(canvas, key, (activeCol + 0.5f) * colW(), 4 * dp + activeRow * rowH + 3 * dp)
        canvas.restore()
    }

    /**
     * ATOK 風 2 段階削除フリックのガイドを、この KeyboardView の左上を (originX, originY) に置いた canvas に描く。
     * 削除キーの左に 行頭削除 (左 1 段)・左全削除 (左 2 段)、上に Delete (上 1 段)・右全削除 (上 2 段) のチップを並べ、
     * 選んでいる段だけをテーマのアクセント色にする。指で隠れないよう、キーボードの上端の帯に操作名のラベルを出す
     */
    fun drawDeleteGuide(canvas: Canvas, originX: Float, originY: Float) {
        val d = dp
        val w = colW()
        if (w <= 0f) return
        val dark = luminance(theme.getValue("panelBg")) < 0.4f
        val keyCx = originX + 4.5f * w
        val keyCy = originY + 4 * d + rowH / 2f
        val kbTop = originY
        val sideCw = minOf(56 * d, w - 10 * d)
        val sideCh = minOf(28 * d, rowH - 16 * d)
        val upCw = minOf(44 * d, w - 10 * d)
        val upCh = minOf(20 * d, (kbTop - 2 * d) / 2 - 1.5f * d).coerceAtLeast(14 * d)
        val left1Cx = originX + 3.5f * w
        val left2Cx = originX + 2.5f * w
        val up1Cy = kbTop - 3 * d - upCh / 2
        val up2Cy = up1Cy - upCh - 2 * d

        drawDeleteChip(canvas, keyCx, keyCy, sideCw, sideCh, "⌫", deleteStage == DEL_CENTER, dark)
        drawDeleteChip(canvas, left1Cx, keyCy, sideCw, sideCh, "|×", deleteStage == DEL_LINE_LEFT, dark)
        drawDeleteChip(canvas, left2Cx, keyCy, sideCw, sideCh, "<<×", deleteStage == DEL_ALL_LEFT, dark)
        drawDeleteChip(canvas, keyCx, up1Cy, upCw, upCh, "×>", deleteStage == DEL_FORWARD, dark)
        drawDeleteChip(canvas, keyCx, up2Cy, upCw, upCh, "×>>", deleteStage == DEL_ALL_RIGHT, dark)

        val label = when (deleteStage) {
            DEL_LINE_LEFT -> "左行頭削除"
            DEL_ALL_LEFT -> "左全削除"
            DEL_FORWARD -> "Delete"
            DEL_ALL_RIGHT -> "右全削除"
            else -> "Backspace"
        }
        val wantedCx = when (deleteStage) {
            DEL_LINE_LEFT -> left1Cx
            DEL_ALL_LEFT -> left2Cx
            else -> keyCx
        }
        // ラベルはキーの上の帯 (候補の帯の高さ 44dp の中) に出し、右端は上向きチップに重ならない所まで
        val maxRight = minOf(canvas.width - 4 * d, keyCx - upCw / 2 - 4 * d)
        drawDeleteLabel(canvas, label, wantedCx, maxRight, kbTop - 22 * d)
    }

    private fun drawDeleteChip(canvas: Canvas, cx: Float, cy: Float, cw: Float, ch: Float, glyph: String, selected: Boolean, dark: Boolean) {
        val d = dp
        val accent = theme.getValue("accent")
        val keyBg = theme.getValue("keyBg")
        val base = blend(keyBg, accent, if (dark) 0.30f else 0.16f)
        delRect.set(cx - cw / 2f, cy - ch / 2f, cx + cw / 2f, cy + ch / 2f)
        val r = minOf(7 * d, ch * 0.32f)
        delChipBg.color = if (selected) accent else base
        canvas.drawRoundRect(delRect, r, r, delChipBg)
        delChipBorder.strokeWidth = (if (selected) 1.6f else 1f) * d
        delChipBorder.color = if (selected) blend(accent, Color.WHITE, 0.45f) else blend(accent, base, 0.45f)
        canvas.drawRoundRect(delRect, r, r, delChipBorder)
        delChipText.textSize = minOf(ch * 0.60f, 16 * d)
        delChipText.color = if (selected) accentInk(accent) else readableInk(base)
        canvas.drawText(glyph, cx, cy - (delChipText.descent() + delChipText.ascent()) / 2, delChipText)
    }

    private fun drawDeleteLabel(canvas: Canvas, text: String, wantedCx: Float, maxRight: Float, cy: Float) {
        val d = dp
        delLabelText.textSize = 19 * d
        val tw = delLabelText.measureText(text)
        val lw = tw + 28 * d
        val lh = 34 * d
        val minL = 4 * d
        val l = (wantedCx - lw / 2f).coerceIn(minL, maxOf(minL, maxRight - lw))
        delRect.set(l, cy - lh / 2f, l + lw, cy + lh / 2f)
        val r = 10 * d
        delRectShadow.set(delRect)
        delRectShadow.offset(0f, 2 * d)
        canvas.drawRoundRect(delRectShadow, r, r, delLabelShadow)
        delLabelBg.color = 0xF7FFFFFF.toInt()
        canvas.drawRoundRect(delRect, r, r, delLabelBg)
        delLabelBorder.strokeWidth = 1.5f * d
        delLabelBorder.color = theme.getValue("accent")
        canvas.drawRoundRect(delRect, r, r, delLabelBorder)
        delLabelText.color = 0xFF111111.toInt()
        canvas.drawText(text, delRect.centerX(), delRect.centerY() - (delLabelText.descent() + delLabelText.ascent()) / 2, delLabelText)
    }

    /** チップの地の色の上で読める字の色 (テーマの字の色が読めなければ黒か白) */
    private fun readableInk(bg: Int): Int {
        val ink = theme.getValue("textPrimary") or 0xFF000000.toInt()
        if (contrast(ink, bg) >= GUIDE_MIN_CONTRAST) return ink
        return if (contrast(bg, Color.BLACK) >= contrast(bg, Color.WHITE)) Color.BLACK else Color.WHITE
    }

    /** アクセント色の上で読める字の色 (onAccent が読めなければ黒か白の読める方) */
    private fun accentInk(bg: Int): Int {
        val on = theme.getValue("onAccent") or 0xFF000000.toInt()
        if (contrast(bg, on) >= GUIDE_MIN_CONTRAST) return on
        return if (contrast(bg, Color.BLACK) >= contrast(bg, Color.WHITE)) Color.BLACK else Color.WHITE
    }

    // ---------------------------------------------------------------- 操作
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                // 2 本目の指が触れたら、前の指のキーをその時点で確定して、新しい指に移る (速く打つと指が重なる)
                if (e.actionMasked == MotionEvent.ACTION_POINTER_DOWN) release(e)
                val i = e.actionIndex
                activeId = e.getPointerId(i)
                activeRow = ((e.getY(i) - 4 * dp) / rowH).toInt().coerceIn(0, 3)
                activeCol = (e.getX(i) / colW()).toInt().coerceIn(0, 4)
                startX = e.getX(i)
                startY = e.getY(i)
                flickDir = 0
                haptic()
                onDown(activeRow, activeCol)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val i = e.findPointerIndex(activeId)
                if (i >= 0) {
                    if (activeRow == 0 && activeCol == 4) {
                        updateDeleteStage(e.getX(i) - startX, e.getY(i) - startY)
                    } else {
                        val d = dir(e.getX(i) - startX, e.getY(i) - startY)
                        if (d != 0) cancelLong()   // 指をずらしたら長押しではない
                        if (d != flickDir) {
                            flickDir = d
                            invalidate()
                        }
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                if (e.getPointerId(e.actionIndex) == activeId) release(e)   // 前の指が後から離れたときは確定済み
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> {
                stopRepeat()
                cancelLong()
                deleteStage = DEL_CENTER
                deleteRepeating = false
                activeRow = -1
                activeCol = -1
                activeId = -1
                invalidate()
            }
        }
        return true
    }

    /** 押している指のキーを確定する (フリックの向きは、その指のいまの位置で決める) */
    private fun release(e: MotionEvent) {
        stopRepeat()
        cancelLong()
        val i = e.findPointerIndex(activeId)
        if (activeRow == 0 && activeCol == 4) {
            // 削除キー: 離した位置の段で実行する (中央なら 1 文字削除 = Backspace)
            if (i >= 0) updateDeleteStage(e.getX(i) - startX, e.getY(i) - startY)
            when (deleteStage) {
                DEL_LINE_LEFT -> h.handleDeleteToLineStart()
                DEL_ALL_LEFT -> h.handleDeleteAllBefore()
                DEL_FORWARD -> h.handleDeleteForward()
                DEL_ALL_RIGHT -> h.handleDeleteAllAfter()
                else -> if (!deleteRepeating) h.handleBackspace()
            }
            deleteStage = DEL_CENTER
            deleteRepeating = false
        } else if (activeRow >= 0 && !longFired && i >= 0) {
            onUp(activeRow, activeCol, dir(e.getX(i) - startX, e.getY(i) - startY))
        }
        activeRow = -1
        activeCol = -1
        activeId = -1
    }

    /** 削除キーの指の位置 (押した所からのずれ) から、いまの段を決める (ATOK 風: 左 1 段 = 行頭削除、左 2 段 = 左全削除、上 1 段 = Delete、上 2 段 = 右全削除) */
    private fun deleteStageFor(dx: Float, dy: Float): Int {
        val left = -dx
        val up = -dy
        return when {
            left >= DEL_STAGE2_DP * dp && left >= up -> DEL_ALL_LEFT
            up >= DEL_STAGE2_DP * dp && up > left -> DEL_ALL_RIGHT
            left >= DEL_STAGE1_DP * dp && left >= up -> DEL_LINE_LEFT
            up >= DEL_STAGE1_DP * dp && up > left -> DEL_FORWARD
            else -> DEL_CENTER
        }
    }

    private fun updateDeleteStage(dx: Float, dy: Float) {
        val st = deleteStageFor(dx, dy)
        if (st == deleteStage) return
        deleteStage = st
        if (st != DEL_CENTER) {
            stopRepeat()   // スライドで別モードに入ったら長押しの連続削除は止める
            deleteRepeating = false
            cancelLong()
        }
        flickDir = when (st) {
            DEL_LINE_LEFT, DEL_ALL_LEFT -> 1
            DEL_FORWARD, DEL_ALL_RIGHT -> 2
            else -> 0
        }
        haptic()
        invalidate()
    }

    // 長押し: 記号 → 片手 (左)、空白 → 片手 (右)。もう一度で元に戻る (HarmonyOS 版と同じキー)
    private var longFired = false
    private var longPress: Runnable? = null

    private fun armLong(action: String) {
        val r = Runnable {
            longFired = true
            haptic()
            special(action)
        }
        longPress = r
        timers.postDelayed(r, LONG_MS)
    }

    private fun cancelLong() {
        longPress?.let { timers.removeCallbacks(it) }
        longPress = null
    }

    /** 押した瞬間に動くキー: ⌫ と ◀ ▶ (押し続けると繰り返す)。記号・空白は長押しを待つ */
    private fun onDown(r: Int, c: Int) {
        longFired = false
        when {
            c == 0 && r == 2 -> armLong("onehand-left")
            c == 4 && r == 2 -> armLong("onehand-right")
        }
        when {
            c == 4 && r == 0 -> {
                // 削除キー: タップは離したとき (release) に 1 文字削除。押し続けたら 500ms で連続削除を始める
                // (押した瞬間には消さない。スライドして上 1 段の Delete などを選んだときに、左の字が先に消えないように)
                deleteStage = DEL_CENTER
                deleteRepeating = false
                startRepeat(500, 100, 100, immediate = false) {
                    if (deleteStage == DEL_CENTER) {
                        deleteRepeating = true
                        h.handleBackspace()
                    }
                }
            }
            c == 0 && r == 1 -> startRepeat(400, 110, 40) { h.handleCursorLeft() }
            c == 4 && r == 1 -> startRepeat(400, 110, 40) { h.handleCursorRight() }
        }
    }

    private fun onUp(r: Int, c: Int, d: Int) {
        if (c == 0) {
            when (r) {
                0 -> h.undoLastDeletion()
                2 -> {
                    h.commitTopCandidate()
                    h.subMode = InputHandler.SubMode.SYMBOL
                    h.updateView()
                }
                3 -> h.cycleInputMode()
            }
            lastAlpha = ""
            return
        }
        if (c == 4) {
            when (r) {
                2 -> h.handleSpaceKey()
                3 -> h.handleEnterKey()
            }
            if (r != 0) lastAlpha = ""
            return
        }
        val key = grid().getOrNull(r)?.getOrNull(c - 1) ?: return
        when {
            key.special == "dakuten" -> when (d) {   // 上 = ゜、下 = 小 (キーに出している字のとおり)。タップと左右は順に切り替え
                2 -> h.handleVariantTo(InputHandler.Variant.HANDAKU)
                4 -> h.handleVariantTo(InputHandler.Variant.SMALL)
                else -> h.handleVariantCycle()
            }
            key.special == "case" -> {
                // 直前に打った小文字を大文字に打ち直す
                if (lastAlpha.isNotEmpty()) {
                    h.handleBackspace()
                    h.handleKeyPress(lastAlpha.uppercase())   // 入力中なら読みに足す (確定すると入力中の字を置き換えてしまう)
                    lastAlpha = ""
                }
            }
            key.special == "punct" -> {
                val p = punct(key.at(d))
                h.handlePunctKey(p)
            }
            h.subMode == InputHandler.SubMode.NUMERIC -> {
                val s = key.at(d)
                if (h.inputState == InputHandler.InputState.IDLE) h.insertText(s) else h.handleDirectKana(s)
            }
            h.inputMode == InputHandler.InputMode.ALPHANUMERIC -> {
                val s = key.at(d).let { if (it.length == 1 && it[0].isLetter()) it.lowercase() else it }
                if (h.inputState == InputHandler.InputState.IDLE) h.insertText(s) else h.handleKeyPress(s)
                lastAlpha = if (s.length == 1 && s[0] in 'a'..'z') s else ""
            }
            else -> h.handleDirectKana(key.at(d))
        }
    }

    private fun startRepeat(delay: Long, interval: Long, fast: Long, immediate: Boolean = true, action: () -> Unit) {
        if (immediate) action()
        val started = System.currentTimeMillis()
        val r = object : Runnable {
            override fun run() {
                action()
                timers.postDelayed(this, if (System.currentTimeMillis() - started > delay + 600) fast else interval)
            }
        }
        repeating = r
        timers.postDelayed(r, delay)
    }

    private fun stopRepeat() {
        repeating?.let { timers.removeCallbacks(it) }
        repeating = null
    }

    private fun dir(dx: Float, dy: Float): Int {
        if (abs(dx) < threshold && abs(dy) < threshold) return 0
        return if (abs(dx) >= abs(dy)) (if (dx > 0) 3 else 1) else (if (dy < 0) 2 else 4)
    }

    /** 向きに字があるキーか (「a/A」のようにフリックの無いキーにはガイドを出さない) */
    private fun hasFlick(key: Tables.FlickKey) =
        key.special != "case" && (key.left != null || key.up != null || key.right != null || key.down != null)

    /** 向き dir の字 (無い向きは空白) */
    private fun guideChar(key: Tables.FlickKey, dir: Int): Char {
        val s = when (dir) {
            1 -> key.left
            2 -> key.up
            3 -> key.right
            4 -> key.down
            else -> key.center
        } ?: return ' '
        return if (s.isEmpty()) ' ' else s[0]
    }

    /**
     * 丸いフリックガイド (Sweet IME のカスタムと同じ): 押しているキーの上に直径 120dp の円を浮かべ、
     * 上下左右と中央の 5 つの字をいつも全部見せる。指で選んでいる向きは、アクセント色の丸いバッジに
     * 高コントラストの字で示す。色はテーマに従う (ライトはアクセントで色づけた白い円、ダークは
     * preview の色を深くした円にアクセントの縁。バッジは accent から作り、字は読める色に決める)
     */
    private fun drawFlickGuide(canvas: Canvas, key: Tables.FlickKey, keyCenterX: Float, keyTop: Float) {
        ensureGuideShaders()
        val d = dp
        val r = GUIDE_RADIUS_DP * d
        // 左右には画面からはみ出さない所へ寄せる
        val cx = if (width < 2 * r + 4 * d) width / 2f else keyCenterX.coerceIn(r + 2 * d, width - r - 2 * d)
        // 押したキーのすぐ上。親のレイアウトは子を切らないので、円は上の候補の帯に重なってよい
        val cy = maxOf(keyTop - 4 * d - r, r - GUIDE_OVERFLOW_DP * d)

        // 字の無い向きを選んでいたら、中央を選んでいることにする
        var selected = flickDir
        if (selected !in 0..4 || guideChar(key, selected) == ' ') selected = 0
        val offset = GUIDE_OFFSET_DP * d
        val br = GUIDE_BADGE_RADIUS_DP * d

        canvas.save()
        canvas.translate(cx, cy)

        // guidePaint は前の描画で縁の半透明の色 (guideRimColor) を入れたままになっている。その alpha は
        // Shader にも掛かるので、そのまま円を描くと下のキーの字が透けて見える。不透明に戻してから塗る
        guidePaint.shader = null
        guidePaint.style = Paint.Style.FILL
        guidePaint.color = Color.BLACK   // alpha 255 に戻す (色は Shader が決める)
        guidePaint.shader = guideShadowShader
        canvas.drawCircle(0f, 2.5f * d, r * 1.10f, guidePaint)
        guidePaint.shader = guideDiscShader
        canvas.drawCircle(0f, 0f, r, guidePaint)
        guidePaint.shader = null
        guidePaint.style = Paint.Style.STROKE
        guidePaint.strokeWidth = 1.5f * d
        guidePaint.color = guideRimColor()
        canvas.drawCircle(0f, 0f, r - 0.75f * d, guidePaint)
        guidePaint.color = Color.BLACK   // 縁の alpha をバッジの塗りに持ち越さない
        guidePaint.style = Paint.Style.FILL

        big.isFakeBoldText = true
        big.color = guideGlyphColor()
        big.textSize = 25 * d
        for (i in 0..4) {
            if (i == selected) continue
            val ch = guideChar(key, i)
            if (ch == ' ') continue
            drawGuideChar(canvas, ch, FLICK_X[i] * offset, FLICK_Y[i] * offset)
        }

        val bx = FLICK_X[selected] * offset
        val by = FLICK_Y[selected] * offset
        guidePaint.shader = guideBadgeShadowShader
        canvas.drawCircle(bx, by + 1.6f * d, br * 1.28f, guidePaint)
        guidePaint.shader = guideBadgeShader
        canvas.drawCircle(bx, by, br, guidePaint)
        guidePaint.shader = null
        big.color = guideBadgeInk()
        big.textSize = 24 * d
        drawGuideChar(canvas, guideChar(key, selected), bx, by)

        big.isFakeBoldText = false
        canvas.restore()
    }

    private fun drawGuideChar(canvas: Canvas, ch: Char, x: Float, y: Float) {
        canvas.drawText(ch.toString(), x, y - (big.descent() + big.ascent()) / 2, big)
    }

    /** 円の縁: ライトは白い光、ダークはアクセントの半透明の光 */
    private fun guideRimColor(): Int =
        if (guideShadersDark) (0x8c shl 24) or (theme.getValue("accent") and 0xffffff) else 0x99FFFFFF.toInt()

    /** 選んでいない 4 つの字の色 (テーマの字の色が円の上で読めなければ黒か白) */
    private fun guideGlyphColor(): Int {
        val ink = theme.getValue("textPrimary") or 0xFF000000.toInt()
        if (contrast(ink, guideDiscMid) >= GUIDE_MIN_CONTRAST) return ink
        return if (contrast(guideDiscMid, Color.BLACK) >= contrast(guideDiscMid, Color.WHITE)) Color.BLACK else Color.WHITE
    }

    /** 選んでいるバッジの字: onAccent がアクセントの上で読めればそれ、読めなければ黒か白の読める方 */
    private fun guideBadgeInk(): Int {
        val accent = theme.getValue("accent")
        val on = theme.getValue("onAccent") or 0xFF000000.toInt()
        if (contrast(accent, on) >= GUIDE_MIN_CONTRAST) return on
        return if (contrast(accent, Color.BLACK) >= contrast(accent, Color.WHITE)) Color.BLACK else Color.WHITE
    }

    /**
     * ガイドの Shader を今のテーマの色で作る (座標はガイドの中心が 0, 0)。描くたびに呼ぶが、
     * ガイドに使う色が変わったときだけ作り直す (毎コマは作らない)
     */
    private fun ensureGuideShaders() {
        val background = theme.getValue("panelBg")
        val key = theme.getValue("keyBg")
        val preview = theme.getValue("previewBg")
        val accent = theme.getValue("accent")
        val dark = luminance(background) < 0.4f
        if (guideShadersReady && guideShadersDark == dark && guideShadersBackground == background
            && guideShadersKey == key && guideShadersPreview == preview && guideShadersAccent == accent) return
        guideShadersReady = true
        guideShadersDark = dark
        guideShadersBackground = background
        guideShadersKey = key
        guideShadersPreview = preview
        guideShadersAccent = accent

        val d = dp
        val r = GUIDE_RADIUS_DP * d
        val shadowA = (if (dark) 0x99 else 0x66) shl 24
        val shadowB = (if (dark) 0x70 else 0x55) shl 24
        guideShadowShader = RadialGradient(0f, 2.5f * d, r * 1.10f,
            intArrayOf(shadowA, shadowB, 0), floatArrayOf(0.78f, 0.87f, 1f), Shader.TileMode.CLAMP)

        val disc: IntArray
        if (dark) {
            // 深い円: 上に preview の色の光、その下にアクセントの光、縁へ向けて背景の色に沈む
            disc = intArrayOf(
                blend(preview, Color.WHITE, 0.14f),
                blend(preview, accent, 0.10f),
                blend(preview, background, 0.55f),
                blend(preview, background, 0.88f),
            )
        } else {
            // つやのある淡い円: 上が白、縁へ向けてキーの色にアクセントを混ぜた色
            disc = intArrayOf(
                blend(Color.WHITE, accent, 0.05f),
                blend(Color.WHITE, accent, 0.20f),
                blend(key, accent, 0.34f),
                blend(key, accent, 0.48f),
            )
        }
        guideDiscMid = disc[2]
        guideDiscShader = RadialGradient(0f, -0.42f * r, r * 1.45f,
            disc, floatArrayOf(0f, 0.36f, 0.72f, 1f), Shader.TileMode.CLAMP)

        val br = GUIDE_BADGE_RADIUS_DP * d
        val badgeShadow = blend(Color.BLACK, accent, if (dark) 0.20f else 0.15f) and 0xffffff
        guideBadgeShadowShader = RadialGradient(0f, 1.6f * d, br * 1.28f,
            intArrayOf((0x66 shl 24) or badgeShadow, (0x40 shl 24) or badgeShadow, 0),
            floatArrayOf(0.72f, 0.85f, 1f), Shader.TileMode.CLAMP)
        guideBadgeShader = RadialGradient(-0.18f * br, -0.38f * br, br * 1.55f,
            intArrayOf(
                blend(accent, Color.WHITE, 0.40f),
                blend(accent, Color.WHITE, 0.12f),
                blend(accent, Color.BLACK, 0.20f),
                blend(accent, Color.BLACK, 0.34f),
            ),
            floatArrayOf(0f, 0.42f, 0.82f, 1f), Shader.TileMode.CLAMP)
    }

    /** 2 色を混ぜる。f は b の割合 (0 で a、1 で b) */
    private fun blend(a: Int, b: Int, f: Float): Int = Color.rgb(
        Math.round(Color.red(a) + (Color.red(b) - Color.red(a)) * f),
        Math.round(Color.green(a) + (Color.green(b) - Color.green(a)) * f),
        Math.round(Color.blue(a) + (Color.blue(b) - Color.blue(a)) * f),
    )

    /** 相対輝度 (0 黒 〜 1 白。WCAG 2.x) */
    private fun luminance(color: Int): Float = 0.2126f * linear(Color.red(color)) + 0.7152f * linear(Color.green(color)) + 0.0722f * linear(Color.blue(color))

    /** sRGB の 1 チャンネル (0..255) を光の量に */
    private fun linear(channel: Int): Float {
        val c = channel / 255f
        return if (c <= 0.03928f) c / 12.92f else Math.pow(((c + 0.055f) / 1.055f).toDouble(), 2.4).toFloat()
    }

    /** 2 色のコントラスト比 (WCAG、1〜21) */
    private fun contrast(a: Int, b: Int): Float {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05f) / (minOf(la, lb) + 0.05f)
    }

    /**
     * フリックガイドは候補の帯より上に重ねて描く (FlickGuideOverlayView) ので、キーの側が
     * 描き直しになったら重ねも描き直す。そうしないとキーの上にガイドの跡が残ることがある
     */
    override fun invalidate() {
        super.invalidate()
        guideOverlay?.invalidate()
    }

    companion object {
        const val LONG_MS = 450L

        /** 丸いフリックガイド: 円の半径と、上下左右の字を置く中心からの距離 (dp。直径 120dp) */
        private const val GUIDE_RADIUS_DP = 60f
        private const val GUIDE_OFFSET_DP = 40f

        /** 選んでいる向きを示すバッジの半径 (dp) */
        private const val GUIDE_BADGE_RADIUS_DP = 19f

        /** ガイドがキーの上にはみ出せる高さ (上の候補の帯 44dp のぶん、dp) */
        private const val GUIDE_OVERFLOW_DP = 44f

        /** ガイドの字に要るコントラスト (WCAG の大きい字の基準) */
        private const val GUIDE_MIN_CONTRAST = 3f

        /** 向き 0 タップ, 1 左, 2 上, 3 右, 4 下 の字の位置 */
        private val FLICK_X = intArrayOf(0, -1, 0, 1, 0)
        private val FLICK_Y = intArrayOf(0, 0, -1, 0, 1)

        /** 削除フリックのしきい値 (dp): 1 段 18dp から、2 段 55dp から */
        private const val DEL_STAGE1_DP = 18f
        private const val DEL_STAGE2_DP = 55f
        /** 削除フリックの段: 0 中央 (Backspace), 1 左 1 段 (行頭削除), 2 左 2 段 (左全削除), 3 上 1 段 (Delete), 4 上 2 段 (右全削除) */
        private const val DEL_CENTER = 0
        private const val DEL_LINE_LEFT = 1
        private const val DEL_ALL_LEFT = 2
        private const val DEL_FORWARD = 3
        private const val DEL_ALL_RIGHT = 4

        private val ASCII_PUNCT = mapOf("、" to ",", "。" to ".", "！" to "!", "？" to "?", "…" to "...")
    }
}

/**
 * 丸いフリックガイドを描くだけの重ね。KkcIme が root の最後の子として画面いっぱいに置く。
 * 候補の帯より上に重なるので、最上段のキーを押しても円の上側 (バッジ) がクリップされずに描ける。
 * 押しても触れない (return false なので、タッチは下の KeyboardView にそのまま届く)
 */
@SuppressLint("ViewConstructor")
class FlickGuideOverlayView(context: Context, private val kb: KeyboardView) : View(context) {
    private val kbLoc = IntArray(2)
    private val myLoc = IntArray(2)

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setWillNotDraw(false)
    }

    /**
     * root (FrameLayout) に MATCH_PARENT の子として入る重ね。View の既定の onMeasure は AT_MOST のとき
     * 親の上限いっぱい (画面の高さ) を返すため、そのままだと root が画面いっぱいの高さになり、IME の窓ごと
     * 全画面になってキーボードが上に寄る (2026-12-26 実機報告)。
     *
     * FrameLayout は MATCH_PARENT の子をもう一度測り直すが、そのループは MATCH_PARENT の子が 2 つ以上
     * あるとき (count > 1) しか走らない。通常のレイアウトでは MATCH_PARENT の子はこの重ねの 1 つだけ
     * (片手モードのときだけ空いた側の pane がもう 1 つある) なので、1 回目 (AT_MOST) に 0 を返すと
     * 二度と測り直されず、高さ 0 のまま何も描かれない (2026-12-26 実機報告: ガイドが一切出ない)。
     * そこで 2 回目の測定には頼らず、1 回目で自分の高さを決める:
     *  - 高さが EXACTLY (2 回目の測定や、高さの決まった親) ならそのサイズ
     *  - そうでなければ、先に測られている先頭の子 blk (キーボード本体。高さ WRAP_CONTENT) の measuredHeight と
     *    root の minimumHeight の大きい方。FrameLayout が root の高さにする値は「子の高さの最大 + root の padding」
     *    なので、padding は足さない (足すと root の高さを押し広げてしまう)
     * 非フローティングでは blk の高さ (＝キーボードの描画領域。root は blk + 下の余白のまま)、
     * フローティングでは root の minimumHeight = 画面の高さ なので画面いっぱいになる (従来どおり、意図どおり)
     */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val wMode = MeasureSpec.getMode(widthMeasureSpec)
        // 幅は root と同じ (EXACTLY = 画面幅ちょうど。AT_MOST でも上限 = root の幅なので押し広げない)
        val w = if (wMode == MeasureSpec.EXACTLY || wMode == MeasureSpec.AT_MOST) MeasureSpec.getSize(widthMeasureSpec) else 0
        val h = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
            MeasureSpec.getSize(heightMeasureSpec)
        } else {
            val p = parent as? ViewGroup
            val blkHeight = if (p != null && p.childCount > 0) p.getChildAt(0).measuredHeight else 0
            maxOf(blkHeight, p?.minimumHeight ?: 0)
        }
        setMeasuredDimension(w, h)
    }

    /**
     * 描画は root (= キーボード本体) の範囲内で完結する: 丸いガイドの一番上は、中心を clamp した位置
     * (キーボード上端の 16dp 下) から円+影の 68.5dp ぶん上がる = キーボード上端の 52.5dp 上。
     * キーボードより上の候補まわり (提案 34dp + 候補の帯 44dp = 78dp) の中に収まる。
     * 削除フリックのチップとラベルもキーボード上端の 45dp 上まで (提案の行が無いときは上の帯が 44dp なので
     * drawDeleteGuide が kbTop = その 44dp に合わせて高さを詰める)。どちらも root の上端 (余白なし) より下に収まる。
     * onMeasure の高さ = blk の高さ = root の上端からキーボード下端までの範囲なので、この描画はすべて入る
     */
    override fun onDraw(canvas: Canvas) {
        if (!kb.guideShown && !kb.deleteGuideShown) return
        kb.getLocationInWindow(kbLoc)
        getLocationInWindow(myLoc)
        val ox = (kbLoc[0] - myLoc[0]).toFloat()
        val oy = (kbLoc[1] - myLoc[1]).toFloat()
        if (kb.deleteGuideShown) kb.drawDeleteGuide(canvas, ox, oy) else kb.drawGuide(canvas, ox, oy)
    }
}

/**
 * キーの字の縮め方。字の大きさは幅 360dp の画面の標準の高さで合わせてある。フローティング (幅 72%・高さ 85%) や
 * 幅の狭い画面・低くした設定でキーが小さくなると、字の大きさが同じままなので上下左右のヒントが真ん中の字に埋もれた
 * (ユーザー 2026-11-26)。キーが基準より小さいときだけ、小さい方の比で字とヒントの位置を縮める (大きくはしない)
 */
internal fun fitScale(keyW: Float, keyH: Float, refW: Float, refH: Float): Float =
    minOf(1f, keyW / refW, keyH / refH).coerceAtLeast(0.55f)
