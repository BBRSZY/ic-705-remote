package com.ic705.app

import android.app.AlertDialog
import android.graphics.Typeface
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import com.ic705.app.ui.IcomFullScreenPage
import com.ic705.protocol.civ.DuplexMode
import com.ic705.protocol.civ.RepeaterPresets
import com.ic705.protocol.civ.ToneMode
import com.ic705.protocol.favorites.ChannelGroup
import com.ic705.protocol.favorites.ChannelScanScope
import com.ic705.protocol.favorites.FavoriteChannel
import com.ic705.protocol.scanner.ScannerStatus
import java.util.Locale

/**
 * 共享「App 内置信道库」面板绑定器：
 * - 同时服务于 `MENU → 信道库（ChannelLibraryDialog）` 与 `中继设置（DUP）` 下半屏；
 * - 共享同一套 `RadioSessionCoordinator` 数据源与分组/排序/编辑操作；
 * - 全程零动画、零拖拽，严格兼容 bodycam 640×960 / 1.4× 字体与纯软件渲染。
 */
class ChannelLibraryPanelBinder(
    private val activity: ComponentActivity,
    private val coordinator: RadioSessionCoordinator,
    private val isLightTheme: Boolean,
    private val container: LinearLayout,
    private val onBackupClick: (() -> Unit)? = null
) {
    private val res = activity.resources
    private val density = res.displayMetrics.density
    private val gapPx = (5 * density).toInt()
    private val btnTextPx = res.getDimension(R.dimen.ic705_dialog_btn_text_size)
    private val bodyTextPx = res.getDimension(R.dimen.ic705_body_text_size)
    private val captionTextPx = res.getDimension(R.dimen.ic705_caption_text_size)
    private val btnH = res.getDimensionPixelSize(R.dimen.ic705_btn_compact_height)
        .coerceAtLeast((36 * density).toInt())

    private val primaryColor = ContextCompat.getColor(
        activity,
        if (isLightTheme) R.color.ic705_light_text_primary else R.color.ic705_text_primary
    )
    private val secondaryColor = ContextCompat.getColor(
        activity,
        if (isLightTheme) R.color.ic705_light_text_secondary else R.color.ic705_text_secondary
    )
    private val cyanColor = ContextCompat.getColor(
        activity,
        if (isLightTheme) R.color.ic705_light_cyan_dark else R.color.ic705_cyan_glow
    )
    private val highlightTextColor = ContextCompat.getColor(activity, R.color.ic705_highlight_row_text)
    private val highlightSubTextColor = ContextCompat.getColor(activity, R.color.ic705_highlight_row_subtext)

    private val groupPickerBtn: Button
    private val groupManageBtn: Button
    private val backupBtn: Button?
    private val addChannelBtn: Button
    private val scanGroupBtn: Button
    private val displayModeBtn: Button
    private val statusText: TextView
    private val listContainer: LinearLayout

    private var lastRenderSignature: Any? = null

    init {
        container.orientation = LinearLayout.VERTICAL
        container.layoutTransition = null

        fun makeBtn(label: String): Button = Button(activity).apply {
            text = label
            minHeight = btnH
            minimumHeight = btnH
            minWidth = 0
            minimumWidth = 0
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            setPadding((4 * density).toInt(), 0, (4 * density).toInt(), 0)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            setTypeface(typeface, Typeface.BOLD)
            IcomFullScreenPage.styleDarkMetalButton(this, isLightTheme)
        }

        val groupRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutTransition = null
        }
        groupPickerBtn = makeBtn("分组：默认分组")
        groupManageBtn = makeBtn(if (onBackupClick != null) "分组" else "分组管理")
        if (onBackupClick != null) {
            backupBtn = makeBtn("备份")
            groupRow.addView(groupPickerBtn, LinearLayout.LayoutParams(0, btnH, 1.50f).apply { marginEnd = gapPx })
            groupRow.addView(groupManageBtn, LinearLayout.LayoutParams(0, btnH, 0.72f).apply { marginEnd = gapPx })
            groupRow.addView(backupBtn, LinearLayout.LayoutParams(0, btnH, 0.72f))
        } else {
            backupBtn = null
            groupRow.addView(groupPickerBtn, LinearLayout.LayoutParams(0, btnH, 1.55f).apply { marginEnd = gapPx })
            groupRow.addView(groupManageBtn, LinearLayout.LayoutParams(0, btnH, 0.95f))
        }
        container.addView(groupRow)

        val actionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, gapPx, 0, gapPx)
            layoutTransition = null
        }
        addChannelBtn = makeBtn("+ 新增").apply {
            IcomFullScreenPage.styleCyanActionButton(this, active = true, isLightTheme = isLightTheme)
        }
        scanGroupBtn = makeBtn("扫当前组")
        displayModeBtn = makeBtn("主显:信道名")
        actionRow.addView(addChannelBtn, LinearLayout.LayoutParams(0, btnH, 1.0f).apply { marginEnd = gapPx })
        actionRow.addView(scanGroupBtn, LinearLayout.LayoutParams(0, btnH, 0.95f).apply { marginEnd = gapPx })
        actionRow.addView(displayModeBtn, LinearLayout.LayoutParams(0, btnH, 1.05f))
        container.addView(actionRow)

        statusText = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
            setTextColor(secondaryColor)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            setPadding(0, 0, 0, gapPx)
        }
        container.addView(statusText)

        container.addView(IcomFullScreenPage.buildDivider(activity, isLightTheme))

        listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutTransition = null
        }
        container.addView(
            listContainer,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        groupPickerBtn.setOnClickListener { showGroupPicker() }
        groupManageBtn.setOnClickListener { showGroupManagerDialog(activity, coordinator, isLightTheme) }
        backupBtn?.setOnClickListener { onBackupClick?.invoke() }
        addChannelBtn.setOnClickListener {
            val activeGrpId = coordinator.uiState.value.channelLibrary.activeGroupId
            ChannelEditorDialog.show(
                activity = activity,
                coordinator = coordinator,
                isLightTheme = isLightTheme,
                editing = null,
                defaultGroupId = activeGrpId
            )
        }
        scanGroupBtn.setOnClickListener {
            coordinator.toggleChannelLibraryScan(
                scopeOverride = ChannelScanScope.CURRENT_GROUP,
                groupIdOverride = coordinator.uiState.value.channelLibrary.activeGroupId
            )
        }
        displayModeBtn.setOnClickListener {
            coordinator.toggleAppChannelPrimaryDisplay()
        }
    }

    fun render(state: RadioUiState) {
        val lib = state.channelLibrary
        val activeGroup = lib.activeGroup()
        val groupChannels = lib.channelsInGroup(activeGroup.id)
        val scanning = state.scannerState.status != ScannerStatus.IDLE
        val sig = listOf(
            activeGroup.id,
            activeGroup.name,
            groupChannels,
            state.activeAppChannelId,
            state.memoryMode,
            scanning,
            state.scannerState.currentChannel?.id,
            lib.groups.size,
            state.appChannelPrimaryDisplay
        )
        if (lastRenderSignature == sig) return
        lastRenderSignature = sig

        groupPickerBtn.text = "${activeGroup.name}（${groupChannels.size}）▾"
        scanGroupBtn.text = if (scanning) "停止扫频" else "扫当前组"
        IcomFullScreenPage.styleBlueSelectButton(scanGroupBtn, scanning, isLightTheme)
        val isFreqPrimary = state.appChannelPrimaryDisplay == AppChannelPrimaryDisplay.FREQUENCY
        displayModeBtn.text = if (isFreqPrimary) "主显:频率" else "主显:信道名"
        IcomFullScreenPage.styleBlueSelectButton(displayModeBtn, isFreqPrimary, isLightTheme)

        val scanCount = groupChannels.count { it.scanEnabled }
        val otherCount = (lib.channels.size - groupChannels.size).coerceAtLeast(0)
        statusText.text = when {
            scanning -> "扫频中：${state.scannerState.currentChannel?.name ?: ""} (${state.scannerState.currentIndex + 1}/${state.scannerState.totalEnabled})"
            groupChannels.isEmpty() && otherCount > 0 -> "当前分组暂无信道（其他分组共有 $otherCount 条，点击上方切换）"
            groupChannels.isEmpty() -> "当前分组暂无信道，点击「+ 新增中继/信道」添加"
            else -> "共 ${lib.groups.size} 组 / 本组 ${groupChannels.size} 条（可扫 $scanCount 条）· 点选即走 CI-V 下发 VFO"
        }

        listContainer.removeAllViews()
        if (groupChannels.isEmpty()) {
            val emptyTv = TextView(activity).apply {
                text = if (otherCount > 0) "本组为空 · 其他分组共有 $otherCount 条信道" else "列表为空"
                setTextSize(TypedValue.COMPLEX_UNIT_PX, bodyTextPx)
                setTextColor(secondaryColor)
                gravity = Gravity.CENTER
                setPadding(0, (18 * density).toInt(), 0, (18 * density).toInt())
            }
            listContainer.addView(emptyTv)
            return
        }

        groupChannels.forEachIndexed { idx, ch ->
            val isActive = state.isAppChannelMode && state.activeAppChannelId == ch.id
            val row = buildChannelRow(ch, isActive, canMoveUp = idx > 0, canMoveDown = idx < groupChannels.lastIndex)
            listContainer.addView(row)
            listContainer.addView(IcomFullScreenPage.buildDivider(activity, isLightTheme))
        }
    }

    private fun buildChannelRow(
        ch: FavoriteChannel,
        isActive: Boolean,
        canMoveUp: Boolean,
        canMoveDown: Boolean
    ): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((6 * density).toInt(), (6 * density).toInt(), (4 * density).toInt(), (6 * density).toInt())
            setBackgroundResource(
                when {
                    isActive -> R.color.ic705_highlight_row_bg
                    isLightTheme -> R.color.ic705_light_display_bg
                    else -> R.color.ic705_display_black
                }
            )
            layoutTransition = null
        }

        val infoCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
            layoutTransition = null
            setOnClickListener { coordinator.tuneToAppChannel(ch) }
        }
        val titleTv = TextView(activity).apply {
            text = ch.name
            setTextSize(TypedValue.COMPLEX_UNIT_PX, bodyTextPx)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(if (isActive) highlightTextColor else primaryColor)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        val detailTv = TextView(activity).apply {
            text = formatChannelDetail(ch)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
            setTextColor(if (isActive) highlightSubTextColor else cyanColor)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            setPadding(0, (2 * density).toInt(), 0, 0)
        }
        infoCol.addView(titleTv)
        infoCol.addView(detailTv)
        row.addView(infoCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = (4 * density).toInt()
        })

        val miniH = (32 * density).toInt()
        val miniW = (30 * density).toInt()
        val miniGap = (3 * density).toInt()

        fun makeMiniBtn(label: String, widthPx: Int = miniW, enabled: Boolean = true): Button = Button(activity).apply {
            text = label
            minWidth = 0
            minimumWidth = 0
            minHeight = miniH
            minimumHeight = miniH
            maxLines = 1
            includeFontPadding = false
            setPadding((2 * density).toInt(), 0, (2 * density).toInt(), 0)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.35f
            IcomFullScreenPage.styleDarkMetalButton(this, isLightTheme)
            layoutParams = LinearLayout.LayoutParams(widthPx, miniH).apply { marginEnd = miniGap }
        }

        val upBtn = makeMiniBtn("↑", enabled = canMoveUp).apply {
            setOnClickListener { coordinator.moveAppChannelUp(ch.id) }
        }
        val downBtn = makeMiniBtn("↓", enabled = canMoveDown).apply {
            setOnClickListener { coordinator.moveAppChannelDown(ch.id) }
        }
        val editBtn = makeMiniBtn("改", widthPx = (34 * density).toInt()).apply {
            setOnClickListener {
                ChannelEditorDialog.show(
                    activity = activity,
                    coordinator = coordinator,
                    isLightTheme = isLightTheme,
                    editing = ch,
                    defaultGroupId = ch.groupId
                )
            }
        }
        val delBtn = makeMiniBtn("删", widthPx = (34 * density).toInt()).apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = 0
            IcomFullScreenPage.styleRedOutlineButton(this, isLightTheme)
            setOnClickListener {
                AlertDialog.Builder(activity)
                    .setTitle("删除信道")
                    .setMessage("确定删除「${ch.name}」吗？")
                    .setPositiveButton("删除") { _, _ ->
                        coordinator.deleteFavorite(ch.id)
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }

        row.addView(upBtn)
        row.addView(downBtn)
        row.addView(editBtn)
        row.addView(delBtn)
        return row
    }

    private fun showGroupPicker() {
        val lib = coordinator.uiState.value.channelLibrary
        val groups = lib.groups
        val items = groups.map { grp ->
            val cnt = lib.channelsInGroup(grp.id).size
            val prefix = if (grp.id == lib.activeGroupId) "● " else ""
            "$prefix${grp.name}（$cnt）"
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle("切换信道分组")
            .setItems(items) { _, which ->
                coordinator.selectChannelLibraryGroup(groups[which].id)
            }
            .setNeutralButton("分组管理") { _, _ ->
                showGroupManagerDialog(activity, coordinator, isLightTheme)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    companion object {

        fun formatChannelDetail(ch: FavoriteChannel): String {
            val rx = String.format(Locale.US, "%.3f", ch.frequencyHz / 1_000_000.0)
            val dup = when (ch.duplex) {
                DuplexMode.SIMPLEX -> "直频"
                DuplexMode.DUP_MINUS -> {
                    val off = ch.repeaterOffsetHz?.let { String.format(Locale.US, "%.3fM", it / 1_000_000.0) } ?: ""
                    "DUP-$off"
                }
                DuplexMode.DUP_PLUS -> {
                    val off = ch.repeaterOffsetHz?.let { String.format(Locale.US, "%.3fM", it / 1_000_000.0) } ?: ""
                    "DUP+$off"
                }
            }
            val tone = when (ch.toneMode) {
                ToneMode.OFF -> ""
                ToneMode.TONE -> " · T:${ch.toneTenthsHz?.let { RepeaterPresets.formatCtcss(it) } ?: "--"}"
                ToneMode.TSQL -> " · TSQL:${ch.toneTenthsHz?.let { RepeaterPresets.formatCtcss(it) } ?: "--"}"
                ToneMode.DTCS -> {
                    val code = ch.dtcsCode ?: 23
                    val pol = ch.dtcsPolarity ?: com.ic705.protocol.civ.DtcsPolarity.NORMAL_NORMAL
                    " · D:${RepeaterPresets.formatDtcs(code, pol)}"
                }
            }
            val scanTag = if (ch.scanEnabled) "" else " · 跳扫"
            return "$rx ${ch.mode.label} · $dup$tone$scanTag"
        }

        fun showGroupManagerDialog(
            activity: ComponentActivity,
            coordinator: RadioSessionCoordinator,
            isLightTheme: Boolean
        ) {
            val density = activity.resources.displayMetrics.density
            val bodyRoot = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((10 * density).toInt(), (8 * density).toInt(), (10 * density).toInt(), (8 * density).toInt())
                setBackgroundResource(if (isLightTheme) R.color.ic705_light_background else R.color.ic705_background)
                layoutTransition = null
            }

            val addBtn = Button(activity).apply {
                text = "+ 新增分组"
                minHeight = (38 * density).toInt()
                IcomFullScreenPage.styleCyanActionButton(this, active = true, isLightTheme = isLightTheme)
            }
            bodyRoot.addView(addBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (38 * density).toInt()).apply {
                bottomMargin = (8 * density).toInt()
            })

            val listCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutTransition = null
            }
            bodyRoot.addView(listCol)

            val dialog = IcomFullScreenPage.createDialog(
                activity = activity,
                coordinator = coordinator,
                isLightTheme = isLightTheme,
                title = "信道分组管理",
                bodyView = bodyRoot
            )

            lateinit var rebuild: () -> Unit
            rebuild = {
                listCol.removeAllViews()
                val lib = coordinator.uiState.value.channelLibrary
                val primaryColor = ContextCompat.getColor(
                    activity,
                    if (isLightTheme) R.color.ic705_light_text_primary else R.color.ic705_text_primary
                )
                lib.groups.forEachIndexed { idx, grp ->
                    val cnt = lib.channelsInGroup(grp.id).size
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding((4 * density).toInt(), (6 * density).toInt(), (4 * density).toInt(), (6 * density).toInt())
                        layoutTransition = null
                    }
                    val tv = TextView(activity).apply {
                        text = "${grp.name}（$cnt）"
                        setTextColor(primaryColor)
                        setTextSize(TypedValue.COMPLEX_UNIT_PX, activity.resources.getDimension(R.dimen.ic705_body_text_size))
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                    row.addView(tv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

                    val miniH = (32 * density).toInt()
                    fun mk(label: String, w: Int = (32 * density).toInt(), enabled: Boolean = true) = Button(activity).apply {
                        text = label
                        minWidth = 0
                        minimumWidth = 0
                        minHeight = miniH
                        minimumHeight = miniH
                        includeFontPadding = false
                        setPadding((2 * density).toInt(), 0, (2 * density).toInt(), 0)
                        isEnabled = enabled
                        alpha = if (enabled) 1f else 0.35f
                        IcomFullScreenPage.styleDarkMetalButton(this, isLightTheme)
                        layoutParams = LinearLayout.LayoutParams(w, miniH).apply { marginEnd = (3 * density).toInt() }
                    }

                    row.addView(mk("↑", enabled = idx > 0).apply {
                        setOnClickListener { coordinator.moveChannelGroupUp(grp.id); rebuild() }
                    })
                    row.addView(mk("↓", enabled = idx < lib.groups.lastIndex).apply {
                        setOnClickListener { coordinator.moveChannelGroupDown(grp.id); rebuild() }
                    })
                    row.addView(mk("改名", w = (46 * density).toInt()).apply {
                        setOnClickListener {
                            promptGroupName(activity, "重命名分组", grp.name) { newName ->
                                if (coordinator.renameChannelGroup(grp.id, newName)) rebuild()
                            }
                        }
                    })
                    row.addView(mk("删", w = (36 * density).toInt(), enabled = lib.groups.size > 1).apply {
                        (layoutParams as LinearLayout.LayoutParams).marginEnd = 0
                        IcomFullScreenPage.styleRedOutlineButton(this, isLightTheme)
                        setOnClickListener {
                            if (cnt == 0) {
                                coordinator.deleteChannelGroup(grp.id, moveChannelsToFallback = true)
                                rebuild()
                            } else {
                                AlertDialog.Builder(activity)
                                    .setTitle("删除分组「${grp.name}」")
                                    .setMessage("该组下有 $cnt 条信道，请选择处理方式：")
                                    .setPositiveButton("迁至其他组") { _, _ ->
                                        coordinator.deleteChannelGroup(grp.id, moveChannelsToFallback = true)
                                        rebuild()
                                    }
                                    .setNeutralButton("一并删除") { _, _ ->
                                        coordinator.deleteChannelGroup(grp.id, moveChannelsToFallback = false)
                                        rebuild()
                                    }
                                    .setNegativeButton("取消", null)
                                    .show()
                            }
                        }
                    })
                    listCol.addView(row)
                    listCol.addView(IcomFullScreenPage.buildDivider(activity, isLightTheme))
                }
            }

            addBtn.setOnClickListener {
                promptGroupName(activity, "新增信道分组", "") { name ->
                    if (coordinator.addChannelGroup(name) != null) {
                        Toast.makeText(activity, "已新增分组：$name", Toast.LENGTH_SHORT).show()
                        rebuild()
                    }
                }
            }

            rebuild()
            dialog.show()
        }

        private fun promptGroupName(
            activity: ComponentActivity,
            title: String,
            initial: String,
            onConfirm: (String) -> Unit
        ) {
            val input = EditText(activity).apply {
                inputType = InputType.TYPE_CLASS_TEXT
                setSingleLine(true)
                hint = "输入分组名称（支持中文）"
                setText(initial)
                setSelection(text.length)
            }
            AlertDialog.Builder(activity)
                .setTitle(title)
                .setView(input)
                .setPositiveButton("确定") { _, _ ->
                    val name = input.text.toString().trim()
                    if (name.isEmpty()) {
                        Toast.makeText(activity, "分组名称不能为空", Toast.LENGTH_SHORT).show()
                    } else {
                        onConfirm(name)
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }
}
