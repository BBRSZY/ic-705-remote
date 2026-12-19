package com.ic705.app.edition

private const val PATH_MATRIX_KEYPAD = "/dev/input/event1"
private const val PATH_QPNP_PON = "/dev/input/event0"

/**
 * DSJ-HECH1A1 实测物理按键与 Linux 内核节点/键码精确映射（getevent -lt 实证）：
 * - /dev/input/event1 (matrix_keypad): PTT(250), SOS(248/KEY_MICMUTE), CAMERA(212), RECORD/REWIND(167), DVR(156)
 * - /dev/input/event0 (qpnp_pon): VOLUMEDOWN(114)
 */
enum class BodycamPhysicalKey(
    val id: String,
    val devicePath: String,
    val linuxCode: Int,
    val androidKeyCode: Int,
    val androidKeyName: String,
    val displayLabel: String,
    val isPrimaryPtt: Boolean = false
) {
    PTT(
        id = "ptt",
        devicePath = PATH_MATRIX_KEYPAD,
        linuxCode = 250,
        androidKeyCode = 286,
        androidKeyName = "KEYCODE_PTT",
        displayLabel = "主PTT(286)",
        isPrimaryPtt = true
    ),
    DVR(
        id = "dvr",
        devicePath = PATH_MATRIX_KEYPAD,
        linuxCode = 156,
        androidKeyCode = 173,
        androidKeyName = "KEYCODE_DVR",
        displayLabel = "DVR录像(173)"
    ),
    CAMERA(
        id = "camera",
        devicePath = PATH_MATRIX_KEYPAD,
        linuxCode = 212,
        androidKeyCode = 27,
        androidKeyName = "KEYCODE_CAMERA",
        displayLabel = "CAMERA拍照(27)"
    ),
    REWIND(
        id = "rewind",
        devicePath = PATH_MATRIX_KEYPAD,
        linuxCode = 167,
        androidKeyCode = 89,
        androidKeyName = "KEYCODE_MEDIA_REWIND",
        displayLabel = "录音/录像(89/130)"
    ),
    SOS(
        id = "sos",
        devicePath = PATH_MATRIX_KEYPAD,
        linuxCode = 248,
        androidKeyCode = 9001,
        androidKeyName = "KEYCODE_SOS",
        displayLabel = "SOS红键(248)"
    ),
    VOLUMEDOWN(
        id = "voldown",
        devicePath = PATH_QPNP_PON,
        linuxCode = 114,
        androidKeyCode = 25,
        androidKeyName = "KEYCODE_VOLUME_DOWN",
        displayLabel = "音量减(25)"
    );

    companion object {
        const val EVENT_MATRIX_KEYPAD = "/dev/input/event1"
        const val EVENT_QPNP_PON = "/dev/input/event0"

        val SIDE_KEYS: List<BodycamPhysicalKey> = entries.filter { !it.isPrimaryPtt }

        fun fromId(id: String?): BodycamPhysicalKey? =
            entries.firstOrNull { it.id == id }

        fun fromLinuxEvent(devicePath: String, linuxCode: Int): BodycamPhysicalKey? =
            entries.firstOrNull { it.devicePath == devicePath && it.linuxCode == linuxCode }
    }
}
