package com.xbw.tv.ui.game

import android.app.Activity
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.xbw.tv.R

/**
 * TV 友好的金手指输入框。
 *
 * 为什么不用 EditText + 系统输入法：电视盒子大多没有 IME，弹出 EditText 后
 * 用户只能看着一个空框（遥控器没有字母键），手动输入形同虚设。这里自绘键盘，
 * 方向键移动、确定键输入，不依赖任何系统输入法。
 *
 * 两页键盘（底部切换）：
 *  - 数字页：`0-9 A-F` + `:` `-` `,` `⌫` —— PAR / FC raw / GBA 的 AR 码都在这一页，
 *    最常用，开面板即落在这里；
 *  - 字母页：`A-Z 0-9` 与 `-` `⌫` —— 只有 Game Genie（FC/SFC/MD）需要字母。
 *
 * 校验交给 [validate]（调用方传 [com.xbw.tv.data.net.CheatCodec.normalize]），
 * 不合法时**不关闭对话框**，避免用户以为加上了、核心却静默丢弃。
 */
class CheatCodeDialog(
    private val activity: Activity,
    private val subtitle: String,
    private val validate: (String) -> String?,
    private val onConfirm: (String) -> Unit,
) {

    private val buffer = StringBuilder()
    private lateinit var display: TextView
    private lateinit var error: TextView
    private lateinit var keyHolder: LinearLayout
    private lateinit var toggle: Button
    private lateinit var dialog: AlertDialog

    private enum class Page { HEX, LETTERS }
    private var page = Page.HEX

    fun show() {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(16), dp(24), dp(12))
        }

        root.addView(TextView(activity).apply {
            text = activity.getString(R.string.cheat_manual_title)
            setTextColor(color(R.color.xbw_text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(activity).apply {
            text = subtitle
            setTextColor(color(R.color.xbw_text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(4), 0, dp(10))
        })

        display = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = ContextCompat.getDrawable(activity, R.drawable.bg_setting_item)
            minHeight = dp(52)
        }
        root.addView(display, matchWidth())

        error = TextView(activity).apply {
            setTextColor(color(R.color.xbw_error))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(2), dp(6), 0, 0)
            visibility = View.GONE
        }
        root.addView(error)

        // 键盘区可滚动：小屏（540dp 高）上 6 行字会顶出去，滚动比截断好。
        // 窗口高度固定 → 用 weight 撑满剩余空间，fillViewport 让行在小屏居中而不是全挤在顶部
        keyHolder = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val scroll = ScrollView(activity).apply {
            addView(keyHolder, matchWidth())
            isVerticalScrollBarEnabled = false
            isFillViewport = true
        }
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ).apply { topMargin = dp(6) })

        val bottom = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        toggle = actionButton(activity.getString(R.string.cheat_keyboard_letters))
        toggle.setOnClickListener { switchPage() }
        val cancel = actionButton(activity.getString(R.string.common_cancel))
        cancel.setOnClickListener { dialog.dismiss() }
        val confirm = actionButton(activity.getString(R.string.common_confirm))
        confirm.setOnClickListener { submit() }
        bottom.addView(toggle)
        bottom.addView(cancel)
        bottom.addView(confirm)
        root.addView(bottom)

        dialog = AlertDialog.Builder(activity).setView(root).create()
        buildPage()
        refresh()

        dialog.setOnShowListener {
            // 弹窗宽度按屏幕给，TV 上默认 dialog 宽度太窄
            val w = (activity.resources.displayMetrics.widthPixels * 0.62f).toInt()
            val h = (activity.resources.displayMetrics.heightPixels * 0.88f).toInt()
            dialog.window?.setLayout(w, h)
            focusFirstKey()
        }
        dialog.show()
    }

    private fun buildPage() {
        keyHolder.removeAllViews()
        val rows = when (page) {
            Page.HEX -> listOf(
                listOf("0", "1", "2", "3"),
                listOf("4", "5", "6", "7"),
                listOf("8", "9", "A", "B"),
                listOf("C", "D", "E", "F"),
                listOf(":", "-", ",", "⌫"),
            )
            Page.LETTERS -> listOf(
                listOf("A", "B", "C", "D", "E", "F"),
                listOf("G", "H", "I", "J", "K", "L"),
                listOf("M", "N", "O", "P", "Q", "R"),
                listOf("S", "T", "U", "V", "W", "X"),
                listOf("Y", "Z", "0", "1", "2", "3"),
                listOf("4", "5", "6", "7", "8", "9"),
                listOf("-", "⌫"),
            )
        }
        for (row in rows) {
            val line = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            for (label in row) line.addView(keyButton(label))
            keyHolder.addView(line)
        }
        toggle.text = activity.getString(
            if (page == Page.HEX) R.string.cheat_keyboard_letters else R.string.cheat_keyboard_hex
        )
    }

    private fun switchPage() {
        page = if (page == Page.HEX) Page.LETTERS else Page.HEX
        buildPage()
        focusFirstKey()
    }

    private fun focusFirstKey() {
        val row = keyHolder.getChildAt(0) as? ViewGroup ?: return
        row.getChildAt(0)?.requestFocus()
    }

    private fun submit() {
        val code = validate(buffer.toString())
        if (code == null) {
            error.text = activity.getString(R.string.cheat_manual_invalid_fmt, subtitle)
            error.visibility = View.VISIBLE
            return
        }
        dialog.dismiss()
        onConfirm(code)
    }

    private fun onKey(label: String) {
        if (label == "⌫") {
            if (buffer.isNotEmpty()) buffer.deleteCharAt(buffer.length - 1)
        } else if (buffer.length < MAX_LEN) {
            buffer.append(label)
        }
        refresh()
    }

    private fun refresh() {
        val empty = buffer.isEmpty()
        display.text =
            if (empty) activity.getString(R.string.cheat_code_placeholder) else buffer.toString()
        display.setTextColor(color(if (empty) R.color.xbw_text_disabled else R.color.xbw_text_primary))
        if (!empty) error.visibility = View.GONE
    }

    private fun keyButton(label: String): Button = Button(activity).apply {
        text = label
        isAllCaps = false
        isFocusable = true
        isFocusableInTouchMode = false
        stateListAnimator = null
        background = ContextCompat.getDrawable(activity, R.drawable.btn_tv)
        setTextColor(color(R.color.xbw_text_primary))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        setPadding(0, 0, 0, 0)
        setOnClickListener { onKey(label) }
        layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply {
            setMargins(dp(3), dp(3), dp(3), dp(3))
        }
    }

    private fun actionButton(label: String): Button = Button(activity).apply {
        text = label
        isAllCaps = false
        isFocusable = true
        isFocusableInTouchMode = false
        stateListAnimator = null
        background = ContextCompat.getDrawable(activity, R.drawable.btn_tv)
        setTextColor(color(R.color.xbw_text_primary))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        minWidth = 0
        minimumWidth = 0
        minHeight = dp(48)
        layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
            setMargins(dp(4), dp(10), dp(4), dp(0))
        }
    }

    private fun matchWidth() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun color(id: Int) = ContextCompat.getColor(activity, id)

    private fun dp(v: Int) =
        (v * activity.resources.displayMetrics.density).toInt().coerceAtLeast(if (v > 0) 1 else 0)

    private companion object {
        /** 最长 FC 多字节码 17 字符；GBA 8+8 = 17；40 足够且能挡住误连按 */
        const val MAX_LEN = 40
    }
}
