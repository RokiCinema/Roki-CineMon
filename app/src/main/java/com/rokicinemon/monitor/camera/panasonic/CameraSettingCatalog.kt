package com.rokicinemon.monitor.camera.panasonic

/**
 * Camera settings that can be changed from the user interface.
 * Panasonic uses different codes for reading (propCode) and writing (paramCode).
 */
enum class CameraSettingCategory(
    val label: String,
    val propCode: Int,
    val paramCode: Int,
    val valueSize: Int,
) {
    ISO("ISO", PanasonicPropertyCode.ISO, PanasonicPropertyCode.ISO_PARAM, 4),
    APERTURE("IRIS", PanasonicPropertyCode.APERTURE_PARAM, PanasonicPropertyCode.APERTURE_PARAM, 2),
    SHUTTER("SHUTTER", PanasonicPropertyCode.SHUTTER_SPEED, PanasonicPropertyCode.SHUTTER_SPEED_PARAM, 4),
    WHITE_BALANCE("WB", PanasonicPropertyCode.WHITE_BALANCE, PanasonicPropertyCode.WHITE_BALANCE_PARAM, 2),
    PHOTO_STYLE("PROFIL", PanasonicPropertyCode.PHOTO_STYLE, PanasonicPropertyCode.PHOTO_STYLE_PARAM, 2);

    /**
     * Builds the UI option list with duplicate codes and duplicate names removed.
     * For white balance, only values with known meanings are shown, in the order defined by the table.
     */
    fun getSelectableOptions(allowed: IntArray): List<Pair<Int, String>> {
        val seenCodes = HashSet<Int>()
        val seenLabels = HashSet<String>()
        val result = ArrayList<Pair<Int, String>>()
        for (code in allowed) {
            if (!seenCodes.add(code)) continue
            // Some PTP descriptors contain additional internal identifiers; these are not selectable ISO or exposure values.
            if (this == ISO && !PanasonicValueCodec.isIsoOptionSelectable(code)) continue
            if (this == APERTURE && !PanasonicValueCodec.isApertureOptionSelectable(code)) continue
            if (this == SHUTTER && (PanasonicValueCodec.formatShutterValue(code) == null || code == 0x00010001)) continue
            if (this == WHITE_BALANCE && PanasonicProtocolCatalog.resolveNameForCode(PanasonicProtocolCatalog.whiteBalance, code) == null) continue
            val label = describeCameraSetting(code)
            if (!seenLabels.add(label)) continue
            result.add(code to label)
        }
        if (this == WHITE_BALANCE) {
            result.sortBy { entry -> PanasonicProtocolCatalog.whiteBalance.indexOfFirst { it.first == entry.first } }
        }
        return result
    }

    /** Returns a readable label for a camera setting value. */
    fun describeCameraSetting(code: Int): String = when (this) {
        ISO -> PanasonicValueCodec.decodeIsoValue(code)
        SHUTTER -> PanasonicValueCodec.formatShutterValue(code) ?: "0x%X".format(code)
        APERTURE -> if (!PanasonicValueCodec.isApertureOptionSelectable(code)) "--"
            else if (code == 0) "auto"
            else PanasonicValueCodec.formatApertureValue(PanasonicValueCodec.decodeApertureValue(code))
        WHITE_BALANCE -> PanasonicProtocolCatalog.resolveNameForCode(PanasonicProtocolCatalog.whiteBalance, code) ?: "0x%04X".format(code)
        PHOTO_STYLE -> PanasonicProtocolCatalog.resolveNameForCode(PanasonicProtocolCatalog.photoStyle, code) ?: "0x%04X".format(code)
    }
}
