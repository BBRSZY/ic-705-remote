package com.ic705.app

import android.app.AlertDialog
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.ic705.app.ui.IcomFullScreenPage
import com.ic705.audio.ReplayState
import com.ic705.protocol.transport.LinkState
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.Locale

/**
 * F2「语音回放与通联录音」全屏 ICOM 原厂固件风页面：
 * - 边缘贴齐 MATCH_PARENT × MATCH_PARENT，#383C40 顶栏 + #000000 液晶纯黑底；
 * - 状态行：左侧 30s 环形缓冲状态 / 仅 Wi-Fi 提示，右侧红框 ● REC MM:SS 徽标；
 * - 2×2 等宽大金属斜角磁贴（回放激活态暗青 #14363A + #30C8C8 边，录音键常驻暗红 #30080C + #E81020 红框）；
 * - 全宽 WAV 列表：#484848 横分隔线，当前试听行整行 #58A0C8 高亮 + 深色文字，右侧「播放」「删除」双金属键。
 */
object VoiceReplayDialog {

    private enum class ActiveReplaySource {
        NONE,
        RECENT_15,
        RECENT_30,
        WAV_FILE
    }

    private var activeDialogRef: WeakReference<Dialog>? = null
    private var activeReplaySource: ActiveReplaySource = ActiveReplaySource.NONE
    private var activePlayingWavName: String? = null

    fun show(
        activity: ComponentActivity,
        coordinator: RadioSessionCoordinator,
        isLightTheme: Boolean
    ) {
        val existing = activeDialogRef?.get()
        if (existing != null && existing.isShowing) {
            return
        }

        coordinator.refreshQsoRecordings()
        coordinator.refreshRingBufferAvailableSec()

        val res = activity.resources
        val density = res.displayMetrics.density
        val hPadPx = (10 * density).toInt()
        val tileGapPx = (8 * density).toInt()
        val btnTextPx = res.getDimension(R.dimen.ic705_btn_text_size)
        val bodyTextPx = res.getDimension(R.dimen.ic705_body_text_size)
        val captionTextPx = res.getDimension(R.dimen.ic705_caption_text_size)
        val tileHeightPx = (48 * density).toInt()
        val rowBtnHeightPx = (36 * density).toInt()

        val primaryColor = ContextCompat.getColor(
            activity,
            if (isLightTheme) R.color.ic705_light_text_primary else R.color.ic705_text_primary
        )
        val secondaryColor = ContextCompat.getColor(
            activity,
            if (isLightTheme) R.color.ic705_light_text_secondary else R.color.ic705_text_secondary
        )
        val mutedColor = ContextCompat.getColor(
            activity,
            if (isLightTheme) R.color.ic705_light_text_muted else R.color.ic705_text_muted
        )
        val cyanColor = ContextCompat.getColor(
            activity,
            if (isLightTheme) R.color.ic705_light_cyan_dark else R.color.ic705_cyan_glow
        )
        val warnColor = ContextCompat.getColor(activity, R.color.ic705_warn)
        val dangerColor = ContextCompat.getColor(activity, R.color.ic705_danger)
        val highlightTextColor = ContextCompat.getColor(activity, R.color.ic705_highlight_row_text)
        val highlightSubTextColor = ContextCompat.getColor(activity, R.color.ic705_highlight_row_subtext)

        val bodyRoot = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(
                if (isLightTheme) R.color.ic705_light_background else R.color.ic705_background
            )
            layoutTransition = null
        }

        // 1. 状态行：左侧缓冲/蓝牙状态文字 + 右侧红框 ● REC 00:18 徽标
        val statusRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                (12 * density).toInt(),
                (10 * density).toInt(),
                (10 * density).toInt(),
                (8 * density).toInt()
            )
            layoutTransition = null
        }

        val statusText = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, bodyTextPx)
            setTextColor(secondaryColor)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }

        val recBadge = TextView(activity).apply {
            text = "● REC 00:00"
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 1
            includeFontPadding = false
            setPadding(
                (10 * density).toInt(),
                (4 * density).toInt(),
                (10 * density).toInt(),
                (4 * density).toInt()
            )
        }

        statusRow.addView(
            statusText,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (8 * density).toInt()
            }
        )
        statusRow.addView(
            recBadge,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        bodyRoot.addView(
            statusRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        // 2. 2×2 等宽大金属斜角磁贴
        fun createTileButton(label: String): Button = Button(activity).apply {
            text = label
            minHeight = tileHeightPx
            minimumHeight = tileHeightPx
            minWidth = 0
            minimumWidth = 0
            gravity = Gravity.CENTER
            maxLines = 1
            includeFontPadding = false
            setPadding((6 * density).toInt(), 0, (6 * density).toInt(), 0)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, btnTextPx)
            setTypeface(typeface, Typeface.BOLD)
        }

        val tileRow1 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(hPadPx, 0, hPadPx, tileGapPx)
            layoutTransition = null
        }
        val btnReplay15 = createTileButton("回放近 15 秒")
        val btnReplay30 = createTileButton("回放近 30 秒")
        tileRow1.addView(
            btnReplay15,
            LinearLayout.LayoutParams(0, tileHeightPx, 1f).apply { marginEnd = tileGapPx }
        )
        tileRow1.addView(
            btnReplay30,
            LinearLayout.LayoutParams(0, tileHeightPx, 1f)
        )
        bodyRoot.addView(
            tileRow1,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val tileRow2 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(hPadPx, 0, hPadPx, (8 * density).toInt())
            layoutTransition = null
        }
        val btnStopReplay = createTileButton("停止回放")
        val btnRecord = createTileButton("开始录音")
        tileRow2.addView(
            btnStopReplay,
            LinearLayout.LayoutParams(0, tileHeightPx, 1f).apply { marginEnd = tileGapPx }
        )
        tileRow2.addView(
            btnRecord,
            LinearLayout.LayoutParams(0, tileHeightPx, 1f)
        )
        bodyRoot.addView(
            tileRow2,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val storageSummaryText = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
            setTextColor(mutedColor)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            setPadding(hPadPx, 0, hPadPx, (8 * density).toInt())
        }
        bodyRoot.addView(
            storageSummaryText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        // 列表顶部 1dp #484848 分隔线
        bodyRoot.addView(IcomFullScreenPage.buildDivider(activity, isLightTheme))

        // 3. 下方全宽 WAV 列表
        val listScroll = ScrollView(activity).apply {
            isFillViewport = true
            setBackgroundResource(
                if (isLightTheme) R.color.ic705_light_display_bg else R.color.ic705_display_black
            )
            layoutTransition = null
        }
        val listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutTransition = null
        }
        listScroll.addView(
            listContainer,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        bodyRoot.addView(
            listScroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        val dialog = IcomFullScreenPage.createDialog(
            activity = activity,
            coordinator = coordinator,
            isLightTheme = isLightTheme,
            title = "语音回放与通联录音",
            bodyView = bodyRoot
        )
        activeDialogRef = WeakReference(dialog)

        btnReplay15.setOnClickListener {
            if (coordinator.replayRecentSeconds(15)) {
                activeReplaySource = ActiveReplaySource.RECENT_15
                activePlayingWavName = null
            }
        }
        btnReplay30.setOnClickListener {
            if (coordinator.replayRecentSeconds(30)) {
                activeReplaySource = ActiveReplaySource.RECENT_30
                activePlayingWavName = null
            }
        }
        btnStopReplay.setOnClickListener {
            activeReplaySource = ActiveReplaySource.NONE
            activePlayingWavName = null
            coordinator.stopAudioReplay()
        }
        btnRecord.setOnClickListener {
            coordinator.toggleQsoRecording()
        }

        fun renderState(state: RadioUiState) {
            val wifiAudioReady = state.linkState == LinkState.READY && state.capabilities.audio
            if (state.replayState != ReplayState.PLAYING) {
                activeReplaySource = ActiveReplaySource.NONE
                activePlayingWavName = null
            }

            val isPlaying15 = wifiAudioReady &&
                state.replayState == ReplayState.PLAYING &&
                activeReplaySource == ActiveReplaySource.RECENT_15
            val isPlaying30 = wifiAudioReady &&
                state.replayState == ReplayState.PLAYING &&
                activeReplaySource == ActiveReplaySource.RECENT_30

            btnReplay15.isEnabled = wifiAudioReady
            btnReplay30.isEnabled = wifiAudioReady
            btnStopReplay.isEnabled = wifiAudioReady && state.replayState == ReplayState.PLAYING
            btnRecord.isEnabled = wifiAudioReady || state.isQsoRecording

            btnReplay15.alpha = if (btnReplay15.isEnabled) 1.0f else 0.50f
            btnReplay30.alpha = if (btnReplay30.isEnabled) 1.0f else 0.50f
            btnStopReplay.alpha = if (btnStopReplay.isEnabled) 1.0f else 0.65f
            btnRecord.alpha = if (btnRecord.isEnabled) 1.0f else 0.50f

            IcomFullScreenPage.styleCyanActionButton(btnReplay15, active = isPlaying15, isLightTheme = isLightTheme)
            IcomFullScreenPage.styleCyanActionButton(btnReplay30, active = isPlaying30, isLightTheme = isLightTheme)
            IcomFullScreenPage.styleDarkMetalButton(btnStopReplay, isLightTheme)
            IcomFullScreenPage.styleRecordRedButton(btnRecord, isLightTheme)

            btnRecord.text = if (state.isQsoRecording) "停止录音" else "开始录音"

            if (!wifiAudioReady) {
                statusText.text = "仅 Wi-Fi 语音模式支持回放与录音"
                statusText.setTextColor(warnColor)
            } else {
                when (state.replayState) {
                    ReplayState.IDLE -> {
                        val availSec = state.ringBufferAvailableSec.coerceIn(0, 30)
                        statusText.text = "环形缓冲可用 ${availSec}/30s"
                        statusText.setTextColor(secondaryColor)
                    }
                    ReplayState.PLAYING -> {
                        val elapsedText = formatDurationMmSs(state.replayElapsedMs / 1000L)
                        val totalText = formatDurationMmSs(state.replayTotalMs / 1000L)
                        val prefix = if (activeReplaySource == ActiveReplaySource.WAV_FILE) "试听中" else "播放中"
                        statusText.text = if (state.replayTotalMs > 0L) {
                            "$prefix $elapsedText / $totalText"
                        } else {
                            "$prefix…"
                        }
                        statusText.setTextColor(cyanColor)
                    }
                    ReplayState.ABORTED_BY_PTT -> {
                        statusText.text = "PTT 已优先打断回放"
                        statusText.setTextColor(warnColor)
                    }
                }
            }

            val totalSizeStr = formatFileSize(state.qsoTotalSizeBytes)
            val warning = state.qsoStorageWarning
            if (!warning.isNullOrBlank()) {
                storageSummaryText.text = "共 ${state.qsoRecordings.size} 条 · $totalSizeStr · ⚠ $warning"
                storageSummaryText.setTextColor(warnColor)
            } else {
                storageSummaryText.text = "共 ${state.qsoRecordings.size} 条录音 · 占用 $totalSizeStr"
                storageSummaryText.setTextColor(mutedColor)
            }

            if (state.isQsoRecording) {
                val totalSec = (state.qsoRecordingDurationMs / 1000L).coerceAtLeast(0L)
                recBadge.text = String.format(Locale.US, "● REC %02d:%02d", totalSec / 60L, totalSec % 60L)
                recBadge.setBackgroundResource(
                    if (isLightTheme) R.drawable.bg_light_btn_record_red else R.drawable.bg_rec_badge_active
                )
                recBadge.setTextColor(dangerColor)
            } else {
                recBadge.text = "● REC 00:00"
                recBadge.setBackgroundResource(
                    if (isLightTheme) R.drawable.bg_light_btn_normal else R.drawable.bg_tx_badge_idle
                )
                recBadge.setTextColor(
                    if (isLightTheme) mutedColor else Color.parseColor("#6A4044")
                )
            }

            listContainer.removeAllViews()
            if (state.qsoRecordings.isEmpty()) {
                val emptyView = TextView(activity).apply {
                    text = "暂无已录通联 WAV 文件。"
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, bodyTextPx)
                    setTextColor(secondaryColor)
                    setPadding(hPadPx, (24 * density).toInt(), hPadPx, (24 * density).toInt())
                    gravity = Gravity.CENTER
                }
                listContainer.addView(emptyView)
                return
            }

            for (item in state.qsoRecordings) {
                val isPlayingThisWav = wifiAudioReady &&
                    state.replayState == ReplayState.PLAYING &&
                    activeReplaySource == ActiveReplaySource.WAV_FILE &&
                    activePlayingWavName == item.name

                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(
                        (12 * density).toInt(),
                        (8 * density).toInt(),
                        (10 * density).toInt(),
                        (8 * density).toInt()
                    )
                    setBackgroundResource(
                        when {
                            isPlayingThisWav -> R.color.ic705_highlight_row_bg
                            isLightTheme -> R.color.ic705_light_display_bg
                            else -> R.color.ic705_display_black
                        }
                    )
                    layoutTransition = null
                }

                val triggerPlayWav = {
                    if (coordinator.playRecordedWav(item.file)) {
                        activeReplaySource = ActiveReplaySource.WAV_FILE
                        activePlayingWavName = item.name
                        renderState(coordinator.uiState.value)
                    }
                }

                val infoBox = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    isClickable = wifiAudioReady
                    setOnClickListener { triggerPlayWav() }
                }

                val nameTv = TextView(activity).apply {
                    text = item.name
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
                    typeface = Typeface.MONOSPACE
                    setTextColor(if (isPlayingThisWav) highlightTextColor else primaryColor)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    includeFontPadding = false
                }

                val metaTv = TextView(activity).apply {
                    text = "${formatDurationMmSs(item.durationSec)} · ${formatFileSize(item.sizeBytes)}"
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
                    setTextColor(if (isPlayingThisWav) highlightSubTextColor else mutedColor)
                    maxLines = 1
                    includeFontPadding = false
                    setPadding(0, (2 * density).toInt(), 0, 0)
                }
                infoBox.addView(nameTv)
                infoBox.addView(metaTv)

                fun createRowActionBtn(label: String): Button = Button(activity).apply {
                    text = label
                    minHeight = rowBtnHeightPx
                    minimumHeight = rowBtnHeightPx
                    minWidth = (42 * density).toInt()
                    minimumWidth = (42 * density).toInt()
                    gravity = Gravity.CENTER
                    maxLines = 1
                    includeFontPadding = false
                    setPadding((6 * density).toInt(), 0, (6 * density).toInt(), 0)
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextPx)
                    setTypeface(typeface, Typeface.BOLD)
                    IcomFullScreenPage.styleDarkMetalButton(this, isLightTheme)
                }

                val playBtn = createRowActionBtn("播放").apply {
                    isEnabled = wifiAudioReady
                    alpha = if (wifiAudioReady) 1.0f else 0.50f
                    setOnClickListener { triggerPlayWav() }
                }

                val shareBtn = createRowActionBtn("分享").apply {
                    setOnClickListener { shareWavFile(activity, item.file) }
                }

                val delBtn = createRowActionBtn("删除").apply {
                    setOnClickListener {
                        val confirm = AlertDialog.Builder(activity)
                            .setTitle("删除录音")
                            .setMessage("确定永久删除「${item.name}」（${formatDurationMmSs(item.durationSec)} · ${formatFileSize(item.sizeBytes)}）吗？")
                            .setPositiveButton("删除") { _, _ ->
                                if (activePlayingWavName == item.name) {
                                    activeReplaySource = ActiveReplaySource.NONE
                                    activePlayingWavName = null
                                    coordinator.stopAudioReplay()
                                }
                                coordinator.deleteQsoRecording(item.file)
                            }
                            .setNegativeButton("取消", null)
                            .show()
                        confirm.getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
                    }
                }

                row.addView(
                    infoBox,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = (4 * density).toInt()
                    }
                )
                row.addView(
                    playBtn,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        rowBtnHeightPx
                    ).apply { marginEnd = (4 * density).toInt() }
                )
                row.addView(
                    shareBtn,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        rowBtnHeightPx
                    ).apply { marginEnd = (4 * density).toInt() }
                )
                row.addView(
                    delBtn,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        rowBtnHeightPx
                    )
                )

                listContainer.addView(
                    row,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                )
                listContainer.addView(IcomFullScreenPage.buildDivider(activity, isLightTheme))
            }
        }

        renderState(coordinator.uiState.value)

        val collectJob = activity.lifecycleScope.launch {
            coordinator.uiState.collect { st ->
                if (dialog.isShowing) {
                    renderState(st)
                }
            }
        }
        val ringTickerJob = activity.lifecycleScope.launch {
            while (isActive && dialog.isShowing) {
                coordinator.refreshRingBufferAvailableSec()
                delay(500L)
            }
        }

        dialog.setOnDismissListener {
            collectJob.cancel()
            ringTickerJob.cancel()
            if (activeDialogRef?.get() === dialog) {
                activeDialogRef = null
            }
        }

        dialog.show()
    }

    private fun shareWavFile(activity: ComponentActivity, file: java.io.File) {
        if (!file.exists()) {
            Toast.makeText(activity, "录音文件不存在", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            val uri = FileProvider.getUriForFile(
                activity,
                "${activity.packageName}.fileprovider",
                file
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "audio/wav"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(Intent.createChooser(intent, "分享通联录音"))
        }.onFailure { err ->
            val msg = if (err is ActivityNotFoundException) "未找到可接收音频的应用" else "分享失败：${err.message ?: err.javaClass.simpleName}"
            Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun formatDurationMmSs(durationSec: Long): String {
        val safe = durationSec.coerceAtLeast(0L)
        return String.format(Locale.US, "%02d:%02d", safe / 60L, safe % 60L)
    }

    private fun formatFileSize(sizeBytes: Long): String {
        val safe = sizeBytes.coerceAtLeast(0L)
        return when {
            safe >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
            else -> "${(safe + 512L) / 1024L} KB"
        }
    }
}
