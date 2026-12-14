package com.paopao.paolink.ui

import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.andrerinas.openheadunit.connection.IcocaBridge
import com.andrerinas.openheadunit.connection.IcocaBridge.Phase

/**
 * 待连接页：盖在手机画面层上面，画面一出来就整个移除。手机端（CarWith 等）发现车机后会弹配对码，
 * 车机这边只要显示同一串数字；宽分区左边说明、右边配对码，窄分区上下排。
 */
internal class WaitingPage(
    private val ui: Ui,
    private val onSettings: () -> Unit,
    private val onRefresh: () -> Unit,
) {
    private val status: TextView
    private val pin: TextView
    private val pinHint: TextView
    private val refresh: TextView
    val view: View

    init {
        val t = ui.tier
        val wide = t == Tier.WIDE
        val root = ui.vertical(t.gap).apply {
            setBackgroundColor(Palette.BG)
            setPadding(ui.dp(t.pad), ui.dp(t.pad * 3 / 4), ui.dp(t.pad), ui.dp(t.pad))
            isClickable = true
        }
        root.addView(header(), ui.matchWidth())

        val body = if (wide) ui.horizontal(t.gap * 2) else ui.vertical(t.gap)
        body.gravity = if (wide) Gravity.CENTER_VERTICAL else Gravity.TOP

        val guide = ui.vertical(t.gap)
        guide.addView(ui.text("用安卓手机连接", t.title, Palette.TEXT, true))
        guide.addView(ui.text("支持小米 CarWith、OPPO Car+ 车联、vivo Jovi InCar", t.subtitle, Palette.TEXT_3))
        val steps = ui.vertical(if (t == Tier.TINY) 14 else 22)
        listOf(
            "手机打开蓝牙和 Wi-Fi，以及车机 Wi-Fi",
            "打开 CarWith、Car+ 车联或 Jovi InCar",
            "在附近设备里选「PaoLink」",
            "核对手机上的配对码和这里一致，点确认",
        ).forEachIndexed { index, text -> steps.addView(step(index + 1, text), ui.matchWidth()) }
        guide.addView(steps, ui.matchWidth())

        val card = ui.vertical(if (t == Tier.TINY) 12 else 20).apply {
            background = ui.rounded(Palette.SURFACE, t.radius, Palette.BORDER, 2)
            setPadding(ui.dp(t.pad), ui.dp(t.pad), ui.dp(t.pad), ui.dp(t.pad * 3 / 4))
            gravity = Gravity.CENTER_HORIZONTAL
        }
        status = ui.chip("", true)
        card.addView(status, ui.wrap())
        pinHint = ui.text("配对码", t.body, Palette.TEXT_3).apply { gravity = Gravity.CENTER }
        card.addView(pinHint, ui.matchWidth())
        pin = ui.number("", if (t == Tier.TINY) 72f else if (t == Tier.NARROW) 96f else 120f, Color.WHITE).apply {
            gravity = Gravity.CENTER
            letterSpacing = 0.12f
        }
        card.addView(pin, ui.matchWidth())
        refresh = ui.linkText("刷新配对码", onRefresh).apply { gravity = Gravity.CENTER }
        card.addView(refresh, ui.wrap())

        if (wide) {
            body.addView(guide, LinearLayout.LayoutParams(0, -2, 1f))
            body.addView(card, LinearLayout.LayoutParams(ui.dp(620), -2))
        } else {
            body.addView(card, ui.matchWidth())
            body.addView(guide, ui.matchWidth())
        }
        root.addView(body, ui.weight(1f, horizontal = false))
        view = root
        render(IcocaBridge.State())
    }

    private fun header(): View {
        val row = ui.horizontal(18)
        row.addView(logo(ui, if (ui.tier == Tier.TINY) 46 else 58))
        row.addView(ui.text("PaoLink", ui.tier.cardTitle - 2, Palette.TEXT, bold = true))
        row.addView(ui.space())
        row.addView(ui.roundIconButton(Icon.GEAR, "设置", onSettings))
        return row
    }

    private fun step(number: Int, text: String): View {
        val row = ui.horizontal(20)
        val size = if (ui.tier == Tier.TINY) 44 else 56
        row.addView(ui.text("$number", ui.tier.body, Palette.ACCENT_TEXT, true).apply {
            gravity = Gravity.CENTER
            background = ui.pill(Palette.ACCENT_SOFT)
            layoutParams = LinearLayout.LayoutParams(ui.dp(size), ui.dp(size))
        })
        row.addView(ui.text(text, ui.tier.body + 2, Palette.TEXT_2), LinearLayout.LayoutParams(0, -2, 1f))
        return row
    }

    fun render(state: IcocaBridge.State) {
        val code = state.pinCode
        status.text = when (state.phase) {
            Phase.Idle -> "正在准备"
            Phase.Advertising -> "等待手机连接"
            Phase.Pairing -> when {
                !state.phoneOnLink -> "等待手机连接"
                code != null -> "等待手机确认"
                else -> "手机正在连接"
            }
            Phase.Connected -> "已连接，正在打开画面"
        }
        pin.text = code?.chunked(3)?.joinToString(" ") ?: "— — —"
        pin.setTextColor(if (code != null) Color.WHITE else Palette.TEXT_4)
        pinHint.text = if (code != null) "配对码" else "手机找到 PaoLink 后这里会显示配对码"
        refresh.visibility = if (state.phase == Phase.Connected) View.GONE else View.VISIBLE
    }
}

internal fun logo(ui: Ui, sizeDp: Int): View = FrameLayout(ui.context).apply {
    background = android.graphics.drawable.GradientDrawable(
        android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(Palette.ACCENT_TOP, Palette.ACCENT_BOTTOM),
    ).apply { cornerRadius = ui.dp(sizeDp * 0.3f).toFloat() }
    addView(IconView(ui.context, Icon.PHONE, Color.WHITE),
        FrameLayout.LayoutParams(ui.dp(sizeDp * 0.5f), ui.dp(sizeDp * 0.5f), Gravity.CENTER))
    layoutParams = LinearLayout.LayoutParams(ui.dp(sizeDp), ui.dp(sizeDp))
}
