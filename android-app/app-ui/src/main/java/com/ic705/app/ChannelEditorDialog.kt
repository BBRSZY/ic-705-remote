package com.ic705.app

import android.app.AlertDialog
import android.app.Dialog
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import com.ic705.app.ui.IcomFullScreenPage
import com.ic705.protocol.civ.DtcsPolarity
import com.ic705.protocol.civ.DuplexMode
import com.ic705.protocol.civ.FilterSlot
import com.ic705.protocol.civ.Mode
import com.ic705.protocol.civ.RepeaterPresets
import com.ic705.protocol.civ.ToneMode
import com.ic705.protocol.favorites.ChannelGroup
import com.ic705.protocol.favorites.FavoriteChannel
import com.ic705.protocol.favorites.RepeaterDuplexMath
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToLong

/**
 * App 内置中继/信道完整参数编辑全屏页（新增 / 编辑共用）：
 * - 原生 UTF-8 中文名称、所属分组、工作模式/滤波、RX 频率、DUP/频差 <-> TX 频率自动联动换算、亚音模式与频点/极性；
 * - 提供「从当前电台读取」一键填充当前电台状态；
 * - 零动画、纯 @color/... 与原生控件，兼容 bodycam 640×960 / 1.4× 字体与软件渲染。
 */
object ChannelEditorDialog {

    private val SUPPORTED_MODES = listOf(
        Mode.FM,
        Mode.AM,
        Mode.USB,
        Mode.LSB,
        Mode.CW,
        Mode.CW_R,
        Mode.RTTY,
        Mode.RTTY_R
    )

    fun show(
        activity: ComponentActivity,
        coordinator: RadioSessionCoordinator,
        isLightTheme: Boolean,
        editing: FavoriteChannel? = null,
        defaultGroupId: String = coordinator.uiState.value.channelLibrary.activeGroupId,
        onSaved: ((FavoriteChannel) -> Unit)? = null
    ) {
        val res = activity.resources
        val density = res.displayMetrics.density
        val hPadPx = (10 * density).toInt()
        val gapPx = (6 * density).toInt()
        val bodyTextPx = res.getDimension(R.dimen.ic705_body_text_size)
        val captionTextPx = res.getDimension(R.dimen.ic705_caption_text_size)
        val btnTextPx = res.getDimension(R.dimen.ic705_dialog_btn_text_size)
        val btnH = res.getDimensionPixelSize(R.dimen.ic705_btn_compact_height)
            .coerceAtLeast((36 * density).toInt())

        val primaryColor = ContextCompat.getColor(
            activity,
            if (isLightTheme) R.color.ic705_light_text_primary else R.color.ic705_text_primary
        )
        val secondaryColor = ContextCompat.getColor(
            activity,
            if (isLightTheme) R.color.ic705_light_text_secondary else R.color.ic705_text_secondary
        )
        val cyanColor = ContextCompat.getColor(
            activity,
            if (isLightTheme) R.color.ic705_light_cyan_dark else R.color.ic705_cyan_glow
        )
        val inputBgRes = if (isLightTheme) R.color.ic705_light_bar_sub else R.color.ic705_bar_sub

        val lib = coordinator.uiState.value.channelLibrary
        val radioState = coordinator.uiState.value
        val groups = lib.groups.ifEmpty { listOf(ChannelGroup.DEFAULT) }

        var selectedGroupId = editing?.groupId?.takeIf { id -> groups.any { it.id == id } }
            ?: defaultGroupId.takeIf { id -> groups.any { it.id == id } }
            ?: groups.first().id
        var selectedMode = editing?.mode ?: radioState.mode
        var selectedFilter = editing?.filter ?: radioState.filter
        var selectedDataMode = editing?.dataMode ?: radioState.dataMode
        var selectedDuplex = editing?.duplex ?: radioState.duplexMode
        var selectedToneMode = editing?.toneMode ?: radioState.toneMode
        var selectedToneTenthsHz = editing?.toneTenthsHz ?: radioState.toneTenthsHz
        var selectedDtcsCode = editing?.dtcsCode ?: radioState.dtcsCode
        var selectedDtcsPolarity = editing?.dtcsPolarity ?: radioState.dtcsPolarity
        var scanEnabled = editing?.scanEnabled ?: true

        val initialRxHz = editing?.frequencyHz ?: radioState.frequencyHz ?: 439_460_000L
        val initialOffsetHz = editing?.repeaterOffsetHz
            ?: when {
                selectedDuplex == DuplexMode.SIMPLEX -> 0L
                radioState.offsetHz > 0L -> radioState.offsetHz
                else -> RepeaterPresets.UHF_OFFSET_HZ
            }
        val initialTxHz = RepeaterDuplexMath.txFrequencyFromDuplex(initialRxHz, selectedDuplex, initialOffsetHz)

        var suppressSync = false

        val bodyRoot = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(if (isLightTheme) R.color.ic705_light_background else R.color.ic705_background)
            layoutTransition = null
        }

        val scroll = ScrollView(activity).apply {
            layoutTransition = null
            isFillViewport = true
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(hPadPx, (8 * density).toInt(), hPadPx, (12 * density).toInt())
            layoutTransition = null
        }
        scroll.addView(content)
        bodyRoot.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        fun makeLabel(text: String): TextView = TextView(activity).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
            setTextColor(secondaryColor)
            includeFontPadding = false
            setPadding(0, (6 * density).toInt(), 0, (2 * density).toInt())
        }

        fun makeInput(hintText: String, numericDecimal: Boolean): EditText = EditText(activity).apply {
            hint = hintText
            inputType = if (numericDecimal) {
                InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            } else {
                InputType.TYPE_CLASS_TEXT
            }
            setSingleLine(true)
            setTextColor(primaryColor)
            setHintTextColor(secondaryColor)
            setBackgroundResource(inputBgRes)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, bodyTextPx)
            minHeight = btnH
            setPadding((8 * density).toInt(), (4 * density).toInt(), (8 * density).toInt(), (4 * density).toInt())
        }

        fun makeBtn(label: String): Button = Button(activity).apply {
            text = label
            minHeight = btnH
            minimumHeight = btnH
            minWidth = 0
            minimumWidth = 0
            maxLines = 1
            includeFontPadding = false
            setPadding((6 * density).toInt(), 0, (6 * density).toInt(), 0)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            setTypeface(typeface, Typeface.BOLD)
            IcomFullScreenPage.styleDarkMetalButton(this, isLightTheme)
        }

        // 顶部：「从当前电台读取」一键导入
        val readRadioBtn = makeBtn("从当前电台读取（频率 / 模式 / 频差 / 亚音）").apply {
            IcomFullScreenPage.styleCyanActionButton(this, active = true, isLightTheme = isLightTheme)
        }
        content.addView(
            readRadioBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, btnH).apply {
                bottomMargin = gapPx
            }
        )

        // 名称（UTF-8 中文）
        content.addView(makeLabel("信道名称（支持中文）"))
        val nameInput = makeInput("例如：本地438.5中继", numericDecimal = false).apply {
            setText(editing?.name.orEmpty())
        }
        content.addView(nameInput, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // 分组 + 工作模式 + 滤波
        val metaRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutTransition = null
            setPadding(0, gapPx, 0, 0)
        }
        val groupBtn = makeBtn("")
        val modeBtn = makeBtn("")
        val filterBtn = makeBtn("")
        metaRow.addView(groupBtn, LinearLayout.LayoutParams(0, btnH, 1.35f).apply { marginEnd = gapPx })
        metaRow.addView(modeBtn, LinearLayout.LayoutParams(0, btnH, 0.9f).apply { marginEnd = gapPx })
        metaRow.addView(filterBtn, LinearLayout.LayoutParams(0, btnH, 0.75f))
        content.addView(metaRow)

        // 接收频率 (RX)
        content.addView(makeLabel("接收频率 RX（MHz）"))
        val rxInput = makeInput("如 439.460000", numericDecimal = true).apply {
            setText(formatMhzInput(initialRxHz))
        }
        content.addView(rxInput, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // 频差方向 + 快捷频差
        content.addView(makeLabel("频差方向与频差值（与发射频率自动换算）"))
        val dupRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutTransition = null
        }
        val dupSimplexBtn = makeBtn("直频")
        val dupMinusBtn = makeBtn("DUP-")
        val dupPlusBtn = makeBtn("DUP+")
        dupRow.addView(dupSimplexBtn, LinearLayout.LayoutParams(0, btnH, 1f).apply { marginEnd = gapPx })
        dupRow.addView(dupMinusBtn, LinearLayout.LayoutParams(0, btnH, 1f).apply { marginEnd = gapPx })
        dupRow.addView(dupPlusBtn, LinearLayout.LayoutParams(0, btnH, 1f))
        content.addView(dupRow)

        val offsetRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (4 * density).toInt(), 0, 0)
            layoutTransition = null
        }
        val offsetInput = makeInput("频差 MHz", numericDecimal = true).apply {
            setText(formatOffsetMhzInput(initialOffsetHz))
        }
        val offsetVhfBtn = makeBtn("0.6M")
        val offsetUhfBtn = makeBtn("5.0M")
        offsetRow.addView(offsetInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f).apply { marginEnd = gapPx })
        offsetRow.addView(offsetVhfBtn, LinearLayout.LayoutParams(0, btnH, 0.85f).apply { marginEnd = gapPx })
        offsetRow.addView(offsetUhfBtn, LinearLayout.LayoutParams(0, btnH, 0.85f))
        content.addView(offsetRow)

        // 发射频率 (TX)
        content.addView(makeLabel("发射频率 TX（MHz，修改将自动反推频差方向与频差值）"))
        val txInput = makeInput("如 434.460000", numericDecimal = true).apply {
            setText(formatMhzInput(initialTxHz))
        }
        content.addView(txInput, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // 亚音模式
        content.addView(makeLabel("收发亚音模式"))
        val toneModeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutTransition = null
        }
        val toneOffBtn = makeBtn("OFF")
        val toneTxBtn = makeBtn("TONE")
        val toneTsqlBtn = makeBtn("TSQL")
        val toneDtcsBtn = makeBtn("DTCS")
        toneModeRow.addView(toneOffBtn, LinearLayout.LayoutParams(0, btnH, 1f).apply { marginEnd = (4 * density).toInt() })
        toneModeRow.addView(toneTxBtn, LinearLayout.LayoutParams(0, btnH, 1f).apply { marginEnd = (4 * density).toInt() })
        toneModeRow.addView(toneTsqlBtn, LinearLayout.LayoutParams(0, btnH, 1f).apply { marginEnd = (4 * density).toInt() })
        toneModeRow.addView(toneDtcsBtn, LinearLayout.LayoutParams(0, btnH, 1f))
        content.addView(toneModeRow)

        // 亚音参数选择行
        val toneValRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (4 * density).toInt(), 0, 0)
            layoutTransition = null
        }
        val ctcssBtn = makeBtn("")
        val dtcsCodeBtn = makeBtn("")
        val dtcsPolBtn = makeBtn("")
        toneValRow.addView(ctcssBtn, LinearLayout.LayoutParams(0, btnH, 1.15f).apply { marginEnd = gapPx })
        toneValRow.addView(dtcsCodeBtn, LinearLayout.LayoutParams(0, btnH, 1f).apply { marginEnd = gapPx })
        toneValRow.addView(dtcsPolBtn, LinearLayout.LayoutParams(0, btnH, 0.7f))
        content.addView(toneValRow)

        // 扫频参与开关 + 摘要提示
        val scanToggleBtn = makeBtn("").apply {
            IcomFullScreenPage.styleBlueSelectButton(this, scanEnabled, isLightTheme)
        }
        content.addView(
            scanToggleBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, btnH).apply {
                topMargin = (8 * density).toInt()
            }
        )

        val previewHintText = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
            setTextColor(cyanColor)
            setPadding(0, (6 * density).toInt(), 0, (4 * density).toInt())
        }
        content.addView(previewHintText)

        // 底部保存/取消行
        val saveRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(hPadPx, (6 * density).toInt(), hPadPx, (8 * density).toInt())
            layoutTransition = null
        }
        val cancelBtn = makeBtn("取消")
        val saveBtn = makeBtn(if (editing == null) "保存新增" else "保存修改").apply {
            IcomFullScreenPage.styleCyanActionButton(this, active = true, isLightTheme = isLightTheme)
        }
        saveRow.addView(cancelBtn, LinearLayout.LayoutParams(0, btnH, 1f).apply { marginEnd = gapPx })
        saveRow.addView(saveBtn, LinearLayout.LayoutParams(0, btnH, 1.4f))
        bodyRoot.addView(IcomFullScreenPage.buildDivider(activity, isLightTheme))
        bodyRoot.addView(saveRow)

        fun parseMhz(raw: String): Long? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val mhz = trimmed.toDoubleOrNull() ?: return null
            if (!mhz.isFinite() || mhz < 0.0) return null
            return (mhz * 1_000_000.0).roundToLong()
        }

        fun updateUiState() {
            val grpName = groups.firstOrNull { it.id == selectedGroupId }?.name ?: ChannelGroup.DEFAULT_GROUP_NAME
            groupBtn.text = "组:$grpName"
            modeBtn.text = selectedMode.label
            filterBtn.text = selectedFilter.name

            IcomFullScreenPage.styleBlueSelectButton(dupSimplexBtn, selectedDuplex == DuplexMode.SIMPLEX, isLightTheme)
            IcomFullScreenPage.styleBlueSelectButton(dupMinusBtn, selectedDuplex == DuplexMode.DUP_MINUS, isLightTheme)
            IcomFullScreenPage.styleBlueSelectButton(dupPlusBtn, selectedDuplex == DuplexMode.DUP_PLUS, isLightTheme)

            IcomFullScreenPage.styleBlueSelectButton(toneOffBtn, selectedToneMode == ToneMode.OFF, isLightTheme)
            IcomFullScreenPage.styleBlueSelectButton(toneTxBtn, selectedToneMode == ToneMode.TONE, isLightTheme)
            IcomFullScreenPage.styleBlueSelectButton(toneTsqlBtn, selectedToneMode == ToneMode.TSQL, isLightTheme)
            IcomFullScreenPage.styleBlueSelectButton(toneDtcsBtn, selectedToneMode == ToneMode.DTCS, isLightTheme)

            ctcssBtn.text = "CTCSS ${RepeaterPresets.formatCtcss(selectedToneTenthsHz)}"
            dtcsCodeBtn.text = "DTCS ${selectedDtcsCode.toString().padStart(3, '0')}"
            dtcsPolBtn.text = selectedDtcsPolarity.label

            val ctcssActive = selectedToneMode == ToneMode.TONE || selectedToneMode == ToneMode.TSQL
            val dtcsActive = selectedToneMode == ToneMode.DTCS
            ctcssBtn.isEnabled = ctcssActive
            ctcssBtn.alpha = if (ctcssActive) 1f else 0.45f
            dtcsCodeBtn.isEnabled = dtcsActive
            dtcsCodeBtn.alpha = if (dtcsActive) 1f else 0.45f
            dtcsPolBtn.isEnabled = dtcsActive
            dtcsPolBtn.alpha = if (dtcsActive) 1f else 0.45f

            offsetInput.isEnabled = selectedDuplex != DuplexMode.SIMPLEX
            offsetInput.alpha = if (selectedDuplex != DuplexMode.SIMPLEX) 1f else 0.45f

            scanToggleBtn.text = if (scanEnabled) "参与自动扫频：开启" else "参与自动扫频：关闭"
            IcomFullScreenPage.styleBlueSelectButton(scanToggleBtn, scanEnabled, isLightTheme)

            val rx = parseMhz(rxInput.text.toString()) ?: 0L
            val tx = parseMhz(txInput.text.toString()) ?: 0L
            val off = parseMhz(offsetInput.text.toString()) ?: 0L
            val toneStr = when (selectedToneMode) {
                ToneMode.OFF -> "无亚音"
                ToneMode.TONE -> "TONE ${RepeaterPresets.formatCtcss(selectedToneTenthsHz)}"
                ToneMode.TSQL -> "TSQL ${RepeaterPresets.formatCtcss(selectedToneTenthsHz)}"
                ToneMode.DTCS -> "DTCS ${RepeaterPresets.formatDtcs(selectedDtcsCode, selectedDtcsPolarity)}"
            }
            previewHintText.text = String.format(
                Locale.US,
                "预览：RX %s / TX %s MHz | %s %sM | %s",
                formatPreviewMhz(rx),
                formatPreviewMhz(tx),
                selectedDuplex.label,
                formatOffsetMhzInput(off),
                toneStr
            )
        }

        fun recalcTxFromDuplex() {
            if (suppressSync) return
            val rx = parseMhz(rxInput.text.toString()) ?: return
            val off = if (selectedDuplex == DuplexMode.SIMPLEX) 0L else (parseMhz(offsetInput.text.toString()) ?: 0L)
            val tx = RepeaterDuplexMath.txFrequencyFromDuplex(rx, selectedDuplex, off)
            suppressSync = true
            try {
                txInput.setText(formatMhzInput(tx))
            } finally {
                suppressSync = false
            }
            updateUiState()
        }

        fun recalcDuplexFromTx() {
            if (suppressSync) return
            val rx = parseMhz(rxInput.text.toString()) ?: return
            val tx = parseMhz(txInput.text.toString()) ?: return
            val (dir, off) = RepeaterDuplexMath.duplexFromTxFrequency(rx, tx)
            selectedDuplex = dir
            suppressSync = true
            try {
                offsetInput.setText(formatOffsetMhzInput(off))
            } finally {
                suppressSync = false
            }
            updateUiState()
        }

        rxInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                recalcTxFromDuplex()
            }
        })
        offsetInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                recalcTxFromDuplex()
            }
        })
        txInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                recalcDuplexFromTx()
            }
        })

        var readRadioJob: Job? = null
        val defaultReadLabel = "从当前电台读取（频率 / 模式 / 频差 / 亚音）"
        readRadioBtn.setOnClickListener {
            if (readRadioJob?.isActive == true) return@setOnClickListener
            readRadioBtn.isEnabled = false
            readRadioBtn.text = "读取中..."
            readRadioJob = activity.lifecycleScope.launch {
                val snapshot = try {
                    coordinator.readCurrentRadioChannelSnapshot(totalTimeoutMs = 1_500L)
                } finally {
                    readRadioBtn.isEnabled = true
                    readRadioBtn.text = defaultReadLabel
                }
                if (snapshot == null) {
                    Toast.makeText(activity, "当前暂无有效电台频率", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                val resolved = resolveSnapshotFormValues(snapshot)
                selectedMode = snapshot.mode
                selectedFilter = snapshot.filter
                selectedDataMode = snapshot.dataMode
                selectedDuplex = resolved.duplex
                val off = resolved.offsetHz
                selectedToneMode = snapshot.toneMode
                selectedToneTenthsHz = snapshot.toneTenthsHz
                selectedDtcsCode = snapshot.dtcsCode
                selectedDtcsPolarity = snapshot.dtcsPolarity

                suppressSync = true
                try {
                    rxInput.setText(formatMhzInput(resolved.rxHz))
                    offsetInput.setText(formatOffsetMhzInput(off))
                    txInput.setText(formatMhzInput(resolved.txHz))
                    if (nameInput.text.toString().isBlank()) {
                        val autoName = snapshot.name.takeIf { it.isNotBlank() }
                            ?: "${formatPreviewMhz(resolved.rxHz)} ${snapshot.mode.label}"
                        nameInput.setText(autoName)
                    }
                } finally {
                    suppressSync = false
                }
                updateUiState()

                val msg = when {
                    snapshot.liveRepliesReceived == 0 -> "未收到实时回包，已填入当前缓存参数"
                    snapshot.fromMemoryMode -> "已读取电台内存信道（${snapshot.liveRepliesReceived} 项响应）"
                    else -> "已读取当前电台实时参数（${snapshot.liveRepliesReceived} 项响应）"
                }
                Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
            }
        }

        groupBtn.setOnClickListener {
            val labels = groups.map { it.name }.toTypedArray()
            AlertDialog.Builder(activity)
                .setTitle("选择所属分组")
                .setItems(labels) { _, which ->
                    selectedGroupId = groups[which].id
                    updateUiState()
                }
                .show()
        }

        modeBtn.setOnClickListener {
            val labels = SUPPORTED_MODES.map { it.label }.toTypedArray()
            AlertDialog.Builder(activity)
                .setTitle("选择工作模式")
                .setItems(labels) { _, which ->
                    selectedMode = SUPPORTED_MODES[which]
                    updateUiState()
                }
                .show()
        }

        filterBtn.setOnClickListener {
            val entries = FilterSlot.entries
            val next = entries[(entries.indexOf(selectedFilter) + 1) % entries.size]
            selectedFilter = next
            updateUiState()
        }

        dupSimplexBtn.setOnClickListener {
            selectedDuplex = DuplexMode.SIMPLEX
            suppressSync = true
            offsetInput.setText("0.000")
            suppressSync = false
            recalcTxFromDuplex()
        }
        dupMinusBtn.setOnClickListener {
            selectedDuplex = DuplexMode.DUP_MINUS
            if ((parseMhz(offsetInput.text.toString()) ?: 0L) == 0L) {
                val rx = parseMhz(rxInput.text.toString()) ?: 0L
                val preset = if (rx in 100_000_000L..200_000_000L) RepeaterPresets.VHF_OFFSET_HZ else RepeaterPresets.UHF_OFFSET_HZ
                suppressSync = true
                offsetInput.setText(formatOffsetMhzInput(preset))
                suppressSync = false
            }
            recalcTxFromDuplex()
        }
        dupPlusBtn.setOnClickListener {
            selectedDuplex = DuplexMode.DUP_PLUS
            if ((parseMhz(offsetInput.text.toString()) ?: 0L) == 0L) {
                val rx = parseMhz(rxInput.text.toString()) ?: 0L
                val preset = if (rx in 100_000_000L..200_000_000L) RepeaterPresets.VHF_OFFSET_HZ else RepeaterPresets.UHF_OFFSET_HZ
                suppressSync = true
                offsetInput.setText(formatOffsetMhzInput(preset))
                suppressSync = false
            }
            recalcTxFromDuplex()
        }

        offsetVhfBtn.setOnClickListener {
            if (selectedDuplex == DuplexMode.SIMPLEX) selectedDuplex = DuplexMode.DUP_MINUS
            suppressSync = true
            offsetInput.setText("0.600")
            suppressSync = false
            recalcTxFromDuplex()
        }
        offsetUhfBtn.setOnClickListener {
            if (selectedDuplex == DuplexMode.SIMPLEX) selectedDuplex = DuplexMode.DUP_MINUS
            suppressSync = true
            offsetInput.setText("5.000")
            suppressSync = false
            recalcTxFromDuplex()
        }

        toneOffBtn.setOnClickListener { selectedToneMode = ToneMode.OFF; updateUiState() }
        toneTxBtn.setOnClickListener { selectedToneMode = ToneMode.TONE; updateUiState() }
        toneTsqlBtn.setOnClickListener { selectedToneMode = ToneMode.TSQL; updateUiState() }
        toneDtcsBtn.setOnClickListener { selectedToneMode = ToneMode.DTCS; updateUiState() }

        ctcssBtn.setOnClickListener {
            val items = RepeaterPresets.CTCSS_TENTHS_HZ.map { RepeaterPresets.formatCtcss(it) }.toTypedArray()
            AlertDialog.Builder(activity)
                .setTitle("选择 CTCSS 亚音频率")
                .setItems(items) { _, which ->
                    selectedToneTenthsHz = RepeaterPresets.CTCSS_TENTHS_HZ[which]
                    updateUiState()
                }
                .show()
        }

        dtcsCodeBtn.setOnClickListener {
            val items = RepeaterPresets.DTCS_CODES.map { it.toString().padStart(3, '0') }.toTypedArray()
            AlertDialog.Builder(activity)
                .setTitle("选择 DTCS 数字亚音码")
                .setItems(items) { _, which ->
                    selectedDtcsCode = RepeaterPresets.DTCS_CODES[which]
                    updateUiState()
                }
                .show()
        }

        dtcsPolBtn.setOnClickListener {
            val entries = DtcsPolarity.entries
            selectedDtcsPolarity = entries[(entries.indexOf(selectedDtcsPolarity) + 1) % entries.size]
            updateUiState()
        }

        scanToggleBtn.setOnClickListener {
            scanEnabled = !scanEnabled
            updateUiState()
        }

        val dialog: Dialog = IcomFullScreenPage.createDialog(
            activity = activity,
            coordinator = coordinator,
            isLightTheme = isLightTheme,
            title = if (editing == null) "新增中继 / 信道" else "编辑中继 / 信道",
            bodyView = bodyRoot
        )

        cancelBtn.setOnClickListener { dialog.dismiss() }
        saveBtn.setOnClickListener {
            val rxHz = parseMhz(rxInput.text.toString())
            if (rxHz == null || !RepeaterDuplexMath.isValidFrequencyHz(rxHz)) {
                Toast.makeText(activity, "请输入有效的接收频率（0.03~470 MHz）", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val txHz = parseMhz(txInput.text.toString()) ?: rxHz
            if (!RepeaterDuplexMath.isValidFrequencyHz(txHz)) {
                Toast.makeText(activity, "发射频率超出 0.03~470 MHz 合法范围", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val offsetHz = if (selectedDuplex == DuplexMode.SIMPLEX) {
                0L
            } else {
                val parsedOff = parseMhz(offsetInput.text.toString()) ?: 0L
                if (!RepeaterDuplexMath.isValidOffsetHz(parsedOff)) {
                    Toast.makeText(activity, "频差超出 0~50 MHz 范围（跨波段异频请用 SPLIT）", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                parsedOff
            }
            val finalName = nameInput.text.toString().trim().ifEmpty {
                String.format(Locale.US, "%.3f %s", rxHz / 1_000_000.0, selectedMode.label)
            }
            val item = FavoriteChannel(
                id = editing?.id ?: UUID.randomUUID().toString(),
                name = finalName,
                frequencyHz = rxHz,
                mode = selectedMode,
                filter = selectedFilter,
                dataMode = selectedDataMode,
                duplex = selectedDuplex,
                repeaterOffsetHz = if (selectedDuplex == DuplexMode.SIMPLEX || offsetHz == 0L) null else offsetHz,
                toneMode = selectedToneMode,
                toneTenthsHz = if (selectedToneMode == ToneMode.TONE || selectedToneMode == ToneMode.TSQL) {
                    selectedToneTenthsHz
                } else {
                    null
                },
                dtcsCode = if (selectedToneMode == ToneMode.DTCS) selectedDtcsCode else null,
                dtcsPolarity = if (selectedToneMode == ToneMode.DTCS) selectedDtcsPolarity else null,
                scanEnabled = scanEnabled,
                groupId = selectedGroupId
            )
            val saved = coordinator.upsertAppChannel(item)
            onSaved?.invoke(saved)
            Toast.makeText(activity, "已保存：${saved.name}", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }

        updateUiState()
        dialog.setOnDismissListener { readRadioJob?.cancel() }
        dialog.show()
    }

    internal data class EditorFormValues(
        val rxHz: Long,
        val txHz: Long,
        val duplex: DuplexMode,
        val offsetHz: Long
    )

    internal fun resolveSnapshotFormValues(snapshot: RadioChannelSnapshot): EditorFormValues {
        val rxHz = snapshot.frequencyHz
        val rawTx = snapshot.txFrequencyHz
        if (snapshot.duplex == DuplexMode.SIMPLEX && rawTx != null && rawTx != rxHz) {
            val (derivedDup, derivedOff) = RepeaterDuplexMath.duplexFromTxFrequency(rxHz, rawTx)
            if (RepeaterDuplexMath.isValidOffsetHz(derivedOff)) {
                return EditorFormValues(
                    rxHz = rxHz,
                    txHz = rawTx,
                    duplex = derivedDup,
                    offsetHz = derivedOff
                )
            }
        }
        val offsetHz = if (snapshot.duplex == DuplexMode.SIMPLEX) 0L else snapshot.offsetHz
        val txHz = RepeaterDuplexMath.txFrequencyFromDuplex(rxHz, snapshot.duplex, offsetHz)
        return EditorFormValues(
            rxHz = rxHz,
            txHz = txHz,
            duplex = snapshot.duplex,
            offsetHz = offsetHz
        )
    }

    internal fun formatPreviewMhz(hz: Long): String {
        val full = String.format(Locale.US, "%.6f", hz / 1_000_000.0).trimEnd('0')
        val dot = full.indexOf('.')
        if (dot < 0) return "$full.0000"
        val decimals = full.length - dot - 1
        return if (decimals < 4) full + "0".repeat(4 - decimals) else full
    }

    internal fun formatMhzInput(hz: Long): String =
        String.format(Locale.US, "%.6f", hz / 1_000_000.0).trimEnd('0').trimEnd('.')

    internal fun formatOffsetMhzInput(hz: Long): String {
        val full = String.format(Locale.US, "%.6f", hz / 1_000_000.0).trimEnd('0')
        val dot = full.indexOf('.')
        if (dot < 0) return "$full.000"
        val decimals = full.length - dot - 1
        return if (decimals < 3) full + "0".repeat(3 - decimals) else full
    }
}
