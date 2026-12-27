package com.xbw.tv.ui.game

import android.annotation.SuppressLint
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.xbw.tv.R
import com.xbw.tv.ui.common.TvFocusAnimator

/**
 * 金手指面板列表：整行点击切换/环切。
 *
 * 行模型 [Row] 对两类金手指通用：
 *  - FC（FCEUmm）：title=名称，subtitle=原始码（ADDR-TYPE-VAL），on=开启；
 *  - 街机（FBNeo）：title=金手指名，subtitle=当前取值（"N - 选项名"），
 *    on=当前取值非 "0 - Disabled"。
 *
 * 状态由 Activity 持有并负责下发核心；adapter 只渲染。
 * 切换单行用 update（notifyItemChanged），整刷用 submit。
 */
class CheatAdapter(
    private val onToggle: (Int) -> Unit,
    private val onLongPress: (Int) -> Unit = {},
) : RecyclerView.Adapter<CheatAdapter.VH>() {

    /**
     * 末行按"下"要落到哪个按钮。FC 面板有「手动输入」+「全部关闭」，街机只有后者，
     * 由 Activity 在渲染前按模式指定（pin 到 GONE 的 View 会让焦点搜索走空）。
     */
    var nextFocusDownId: Int = R.id.btn_cheat_add

    data class Row(val title: String, val subtitle: String, val on: Boolean)

    private var rows: List<Row> = emptyList()

    @SuppressLint("NotifyDataSetChanged")
    fun submit(list: List<Row>) {
        rows = list
        notifyDataSetChanged()
    }

    fun update(position: Int, row: Row) {
        if (position !in rows.indices) return
        rows = rows.toMutableList().also { it[position] = row }
        notifyItemChanged(position)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_cheat, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(rows[position], position)
    }

    override fun getItemCount() = rows.size

    inner class VH(view: View) : RecyclerView.ViewHolder(view) {
        private val name: TextView = view.findViewById(R.id.cheat_name)
        private val code: TextView = view.findViewById(R.id.cheat_code)
        private val state: TextView = view.findViewById(R.id.cheat_state)

        init {
            // 注意：这里刻意不用 TvFocusAnimator 的"抬到最前"——它的 bringChildToFront
            // 会打乱 RecyclerView 的子视图顺序，配合 notifyItemChanged 动画会把行挪丢
            // （实机复现：开启一条金手指后相邻行消失）。面板行数少、不会互相裁切，
            // 纯缩放足够，所以 liftToFront = false。
            TvFocusAnimator.attach(view, scaleFocused = 1.03f, liftToFront = false)
            view.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onToggle(pos)
            }
            // 长按：手动码删除（站点码不可删，Activity 里按 key 前缀判断）
            view.setOnLongClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onLongPress(pos)
                true
            }
        }

        fun bind(row: Row, position: Int) {
            name.text = row.title
            if (row.subtitle.isBlank()) {
                code.visibility = View.GONE
            } else {
                code.visibility = View.VISIBLE
                code.text = row.subtitle
            }
            state.text = if (row.on) name.context.getString(R.string.cheat_state_on)
            else name.context.getString(R.string.cheat_state_off)
            state.setTextColor(if (row.on) 0xFF7CE38B.toInt() else 0x66FFFFFF.toInt())
            // RecyclerView 内部吞掉自己的 nextFocusDown（只对"当前获焦子 View"上的
            // 显式 pin 生效）：到末行必须给行本身设 nextFocusDown，否则方向键
            // 走不出列表、下面的按钮永远够不着（实机 .37 复现）。
            itemView.nextFocusDownId =
                if (position == itemCount - 1) nextFocusDownId else View.NO_ID
        }
    }
}
