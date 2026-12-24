package com.ic705.app

import android.app.Activity
import android.app.AlertDialog
import android.widget.Button
import android.widget.Toast
import com.ic705.app.databinding.ActivityFeatureSettingsBinding
import com.ic705.protocol.civ.DtcsPolarity
import com.ic705.protocol.civ.DuplexMode
import com.ic705.protocol.civ.RepeaterPresets
import com.ic705.protocol.civ.ToneMode
import java.util.Locale
import kotlin.math.roundToLong

/**
 * 功能设置页「中继设置」独立模块绑定器。
 * 精简保留差频（直频 / DUP- / DUP+）、频差与亚音设置。
 */
object RepeaterModuleBinder {

    fun parseCustomOffsetMhzToHz(input: String): Long? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null
        val mhz = trimmed.toDoubleOrNull() ?: return null
        if (!mhz.isFinite() || mhz < 0.0 || mhz > 50.0) return null
        return (mhz * 1_000_000.0).roundToLong()
    }

    fun formatRepeaterSummary(state: RadioUiState): String {
        val modeLabel = when {
            state.memoryMode -> "MEMO CH${state.memoryChannel}"
            state.isAppChannelMode -> {
                val grp = state.activeAppGroup?.name
                val ch = state.activeAppChannel?.name
                if (!grp.isNullOrBlank() && !ch.isNullOrBlank()) "APP $grp·$ch" else "APP CH"
            }
            else -> "VFO"
        }
        val offsetMhz = String.format(Locale.US, "%.3fM", state.offsetHz / 1_000_000.0)
        val toneLabel = when (state.toneMode) {
            ToneMode.OFF -> "OFF"
            ToneMode.TONE -> "TONE ${RepeaterPresets.formatCtcss(state.toneTenthsHz)}"
            ToneMode.TSQL -> "TSQL ${RepeaterPresets.formatCtcss(state.toneTenthsHz)}"
            ToneMode.DTCS -> "DTCS ${RepeaterPresets.formatDtcs(state.dtcsCode, state.dtcsPolarity)}"
        }
        return "$modeLabel | ${state.duplexMode.label} $offsetMhz | $toneLabel"
    }

    fun bind(activity: Activity, binding: ActivityFeatureSettingsBinding, coordinator: RadioSessionCoordinator) {
        binding.repeaterSimplexButton.setOnClickListener { coordinator.setDuplexMode(DuplexMode.SIMPLEX) }
        binding.repeaterDupMinusButton.setOnClickListener { coordinator.setDuplexMode(DuplexMode.DUP_MINUS) }
        binding.repeaterDupPlusButton.setOnClickListener { coordinator.setDuplexMode(DuplexMode.DUP_PLUS) }

        binding.repeaterOffsetVhfButton.setOnClickListener {
            coordinator.setOffsetFrequency(RepeaterPresets.VHF_OFFSET_HZ)
            binding.repeaterOffsetInput.setText("0.600")
        }
        binding.repeaterOffsetUhfButton.setOnClickListener {
            coordinator.setOffsetFrequency(RepeaterPresets.UHF_OFFSET_HZ)
            binding.repeaterOffsetInput.setText("5.000")
        }
        binding.repeaterOffsetApplyButton.setOnClickListener {
            val hz = parseCustomOffsetMhzToHz(binding.repeaterOffsetInput.text.toString())
            if (hz == null) {
                Toast.makeText(activity, "请输入 0~50 MHz 有效频差", Toast.LENGTH_SHORT).show()
            } else {
                coordinator.setOffsetFrequency(hz)
            }
        }

        binding.repeaterToneOffButton.setOnClickListener { coordinator.setToneMode(ToneMode.OFF) }
        binding.repeaterToneTxButton.setOnClickListener { coordinator.setToneMode(ToneMode.TONE) }
        binding.repeaterToneTsqlButton.setOnClickListener { coordinator.setToneMode(ToneMode.TSQL) }
        binding.repeaterToneDtcsButton.setOnClickListener { coordinator.setToneMode(ToneMode.DTCS) }

        binding.repeaterCtcssPickButton.setOnClickListener {
            val items = RepeaterPresets.CTCSS_TENTHS_HZ.map { RepeaterPresets.formatCtcss(it) }.toTypedArray()
            AlertDialog.Builder(activity)
                .setTitle("选择标准 CTCSS 频率")
                .setItems(items) { _, which ->
                    coordinator.setToneFrequency(RepeaterPresets.CTCSS_TENTHS_HZ[which])
                }
                .show()
        }

        binding.repeaterDtcsPickButton.setOnClickListener {
            val items = RepeaterPresets.DTCS_CODES.map { it.toString().padStart(3, '0') }.toTypedArray()
            AlertDialog.Builder(activity)
                .setTitle("选择标准 DTCS 码")
                .setItems(items) { _, which ->
                    coordinator.setDtcs(RepeaterPresets.DTCS_CODES[which])
                }
                .show()
        }

        binding.repeaterDtcsPolarityButton.setOnClickListener {
            val entries = DtcsPolarity.entries
            val curIdx = entries.indexOf(coordinator.uiState.value.dtcsPolarity)
            val next = entries[(curIdx + 1) % entries.size]
            coordinator.setDtcs(coordinator.uiState.value.dtcsCode, next)
        }

        val initialOffset = coordinator.uiState.value.offsetHz
        binding.repeaterOffsetInput.setText(String.format(Locale.US, "%.3f", initialOffset / 1_000_000.0))
    }

    fun render(
        binding: ActivityFeatureSettingsBinding,
        coordinator: RadioSessionCoordinator
    ) {
        val s = coordinator.uiState.value
        binding.repeaterSummaryText.text = formatRepeaterSummary(s)

        setActive(binding.repeaterSimplexButton, s.duplexMode == DuplexMode.SIMPLEX)
        setActive(binding.repeaterDupMinusButton, s.duplexMode == DuplexMode.DUP_MINUS)
        setActive(binding.repeaterDupPlusButton, s.duplexMode == DuplexMode.DUP_PLUS)

        setActive(binding.repeaterOffsetVhfButton, s.offsetHz == RepeaterPresets.VHF_OFFSET_HZ)
        setActive(binding.repeaterOffsetUhfButton, s.offsetHz == RepeaterPresets.UHF_OFFSET_HZ)

        setActive(binding.repeaterToneOffButton, s.toneMode == ToneMode.OFF)
        setActive(binding.repeaterToneTxButton, s.toneMode == ToneMode.TONE)
        setActive(binding.repeaterToneTsqlButton, s.toneMode == ToneMode.TSQL)
        setActive(binding.repeaterToneDtcsButton, s.toneMode == ToneMode.DTCS)

        binding.repeaterCtcssPickButton.text = "CTCSS: ${RepeaterPresets.formatCtcss(s.toneTenthsHz)}"
        binding.repeaterDtcsPickButton.text = "DTCS: ${s.dtcsCode.toString().padStart(3, '0')}"
        binding.repeaterDtcsPolarityButton.text = s.dtcsPolarity.label

        val formattedOffset = String.format(Locale.US, "%.3f", s.offsetHz / 1_000_000.0)
        if (!binding.repeaterOffsetInput.hasFocus() &&
            binding.repeaterOffsetInput.text.toString() != formattedOffset
        ) {
            binding.repeaterOffsetInput.setText(formattedOffset)
        }
    }

    private fun setActive(button: Button, active: Boolean) {
        ThemeHelper.styleToggleButton(
            button,
            active,
            ThemeHelper.isLightTheme(button.context)
        )
    }
}
