package com.ic705.protocol.civ

/** IC-705 工作模式在 CI-V 线上的字节值。 */
enum class Mode(val wire: Int, val label: String) {
    LSB(0x00, "LSB"),
    USB(0x01, "USB"),
    AM(0x02, "AM"),
    CW(0x03, "CW"),
    RTTY(0x04, "RTTY"),
    FM(0x05, "FM"),
    WFM(0x06, "WFM"),
    CW_R(0x07, "CW-R"),
    RTTY_R(0x08, "RTTY-R"),
    DV(0x17, "DV");

    companion object {
        fun fromWire(value: Int): Mode? = entries.firstOrNull { it.wire == value }
    }
}

/** 滤波器挡位，wire 值即 0x26 的 filter 字节 1..3。 */
enum class FilterSlot(val wire: Int) {
    FIL1(1), FIL2(2), FIL3(3);

    companion object {
        fun fromWire(value: Int): FilterSlot? = entries.firstOrNull { it.wire == value }
    }
}

/** 0x26 读回的 VFO 选择字节。 */
enum class CivVfo(val wire: Int) {
    SELECTED(0x00),
    UNSELECTED(0x01);

    companion object {
        fun fromWire(value: Int): CivVfo? = entries.firstOrNull { it.wire == value }
    }
}
