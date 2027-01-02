// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors (original AirPilot code)
// LUNA fork: new bottom navigation component

package io.luna.android.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.luna.android.R

/**
 * LUNA floating bottom navigation dock with five tabs:
 * Home, Assistant, Automations, Memory, Settings.
 */
internal class LunaBottomNav(
    context: Context,
    private val onSelect: (Int) -> Unit,
) : LinearLayout(context) {

    data class Item(val label: String, val iconRes: Int)

    val items = listOf(
        Item("Home", R.drawable.ic_nav_home),
        Item("Assistant", R.drawable.ic_nav_assistant),
        Item("Automations", R.drawable.ic_nav_automations),
        Item("Memory", R.drawable.ic_nav_memory),
        Item("Settings", R.drawable.ic_nav_settings),
    )

    private val dp = { v: Int -> UiKit.dp(context, v) }
    private val containers = ArrayList<LinearLayout>()
    private val icons = ArrayList<ImageView>()
    private val labels = ArrayList<TextView>()
    private val indicators = ArrayList<View>()
    private var selected = 0

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = UiKit.roundedBg(context, 0xd90a1a12.toInt(), 30, 0x3339ff14)
        setPadding(dp(6), dp(6), dp(6), dp(6))
        elevation = dp(8).toFloat()
        for ((idx, item) in items.withIndex()) {
            val col = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                isClickable = true
                isFocusable = true
                setPadding(dp(2), dp(6), dp(2), dp(6))
                setOnClickListener {
                    select(idx, notify = true)
                }
            }
            val indicator = View(context).apply {
                background = UiKit.roundedBg(context, 0xff39ff14.toInt(), 999, 0)
                visibility = INVISIBLE
            }
            col.addView(indicator, LayoutParams(dp(18), dp(3)))
            val icon = ImageView(context).apply {
                setImageResource(item.iconRes)
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                scaleType = ImageView.ScaleType.CENTER_INSIDE
            }
            col.addView(icon, LayoutParams(dp(21), dp(21)).apply { topMargin = dp(5) })
            val label = TextView(context).apply {
                text = item.label
                textSize = 9.5f
                letterSpacing = 0.01f
                gravity = Gravity.CENTER
                maxLines = 1
                includeFontPadding = false
                setPadding(0, dp(3), 0, 0)
            }
            col.addView(label, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(col, LayoutParams(0, WRAP_CONTENT, 1f))
            containers.add(col)
            icons.add(icon)
            labels.add(label)
            indicators.add(indicator)
        }
        render()
    }

    private fun select(index: Int, notify: Boolean) {
        if (index !in items.indices) return
        selected = index
        render()
        if (notify) onSelect(index)
    }

    /** Programmatic selection without firing the callback (used when a screen builds). */
    fun setSelected(index: Int) {
        if (index in items.indices) {
            selected = index
            render()
        }
    }

    private fun render() {
        for (i in items.indices) {
            val on = i == selected
            val tint = if (on) UiKit.ACCENT else UiKit.MUTED
            icons[i].imageTintList = ColorStateList.valueOf(tint)
            labels[i].text = items[i].label
            labels[i].setTextColor(tint)
            labels[i].typeface = Typeface.create(
                "sans-serif-medium",
                if (on) Typeface.BOLD else Typeface.NORMAL,
            )
            indicators[i].visibility = if (on) VISIBLE else INVISIBLE
            containers[i].animate()
                .scaleX(if (on) 1.04f else 1f)
                .scaleY(if (on) 1.06f else 1f)
                .setDuration(170L)
                .start()
        }
    }
}
