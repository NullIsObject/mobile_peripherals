package com.example.mobile_peripherals

import kotlin.math.roundToInt

enum class PtpInputMode(val wireValue: String) {
    AWAITING_HOST("awaitingHost"),
    MOUSE_FALLBACK("mouseFallback"),
    PRECISION_TOUCHPAD("precisionTouchpad"),
}

enum class PtpReportProfile {
    FULL,
    COMPACT,
}

enum class PtpDescriptorKind {
    FULL,
    COMPACT,
    MOUSE_FALLBACK,
}

data class PtpDescriptorPlan(
    val descriptor: ByteArray,
    val kind: PtpDescriptorKind,
    val maxContacts: Int,
    val reportProfile: PtpReportProfile?,
)

enum class HapticWaveform(
    val reportOrdinal: Int?,
    val usageId: Int,
    val durationMs: Int,
) {
    NONE(1, 0x1001, 0),
    STOP(2, 0x1002, 0),
    HOVER(3, 0x1008, 10),
    COLLIDE(4, 0x1012, 16),
    ALIGN(5, 0x1013, 12),
    STEP(6, 0x1014, 20),
    GROW(7, 0x1015, 28),
    PRESS(8, 0x1006, 28),
    RELEASE(9, 0x1007, 18),
    SUCCESS(10, 0x1009, 36),
    ERROR(11, 0x100A, 32),
    ;

    companion object {
        fun fromOrdinal(ordinal: Int): HapticWaveform =
            entries.firstOrNull { it.reportOrdinal == ordinal } ?: NONE
    }
}

data class PtpContactInput(
    val contactId: Int,
    val normalizedX: Float,
    val normalizedY: Float,
    val normalizedPressure: Float,
    val normalizedWidth: Float,
    val normalizedHeight: Float,
    val tip: Boolean,
    val confidence: Boolean,
)

data class PtpTouchFrame(
    val scanTime: Int,
    val buttonMask: Int,
    val contacts: List<PtpContactInput>,
)

data class HapticCommand(
    val waveform: HapticWaveform,
    val intensityLevel: Int,
    val repeatCount: Int,
    val retriggerPeriodMs: Int,
    val cutoffTimeMs: Int,
)

object PtpReportIds {
    const val MOUSE = 1
    const val CONFIGURATION = 2
    const val TOUCHPAD = 3
    const val DEVICE_CAPABILITIES = 4
    const val CERTIFICATION = 5
    const val SELECTIVE_REPORTING = 6
    const val LATENCY_MODE = 7
    const val BUTTON_PRESS_THRESHOLD = 8
    const val HAPTIC_INTENSITY = 9
    const val HAPTIC_WAVEFORM_INFO = 10
    const val HAPTIC_OUTPUT = 11
}

object PrecisionTouchpadProtocol {
    const val MAX_CONTACTS = 5
    const val COMPACT_MAX_CONTACTS = 3
    const val TOUCHPAD_REPORT_LENGTH = 44
    const val COMPACT_TOUCHPAD_REPORT_LENGTH = 19
    const val DEVICE_CAPABILITY_REPORT_LENGTH = 1
    const val CONFIGURATION_REPORT_LENGTH = 1
    const val SELECTIVE_REPORTING_LENGTH = 1
    const val LATENCY_MODE_REPORT_LENGTH = 1
    const val BUTTON_THRESHOLD_REPORT_LENGTH = 2
    const val HAPTIC_INTENSITY_REPORT_LENGTH = 1
    const val HAPTIC_WAVEFORM_INFO_REPORT_LENGTH = 27
    const val HAPTIC_OUTPUT_REPORT_LENGTH = 7
    const val ANDROID_DESCRIPTOR_ARGUMENT_LIMIT = 2048
    const val CLASSIC_HID_DESCRIPTOR_BUDGET = 400
    const val DEFAULT_BUTTON_LEVEL = 2
    const val DEFAULT_HAPTIC_INTENSITY_LEVEL = 2
    const val MAX_HAPTIC_INTENSITY_LEVEL = 4

    private val buttonThresholds = floatArrayOf(0.50f, 0.65f, 0.80f)
    private val hostWaveforms =
        arrayOf(
            HapticWaveform.HOVER,
            HapticWaveform.COLLIDE,
            HapticWaveform.ALIGN,
            HapticWaveform.STEP,
            HapticWaveform.GROW,
            HapticWaveform.PRESS,
            HapticWaveform.RELEASE,
            HapticWaveform.SUCCESS,
            HapticWaveform.ERROR,
        )

    fun buttonThresholdForLevel(level: Int): Float =
        buttonThresholds[level.coerceIn(1, buttonThresholds.size) - 1]

    fun buttonMaskFor(contacts: List<PtpContactInput>, threshold: Float): Int {
        val pressed =
            contacts.any {
                it.tip && it.confidence && it.normalizedPressure > threshold
            }
        return if (pressed) 0x01 else 0
    }

    fun parseInputMode(data: ByteArray): PtpInputMode {
        val value = data.firstOrNull()?.toInt()?.and(0xff) ?: 0
        return if (value == 3) {
            PtpInputMode.PRECISION_TOUCHPAD
        } else {
            PtpInputMode.MOUSE_FALLBACK
        }
    }

    fun parseSelectiveReporting(data: ByteArray): Pair<Boolean, Boolean> {
        val value = data.firstOrNull()?.toInt()?.and(0xff) ?: 0x03
        return ((value and 0x01) != 0) to ((value and 0x02) != 0)
    }

    fun parseButtonThresholdLevel(data: ByteArray): Int =
        (data.firstOrNull()?.toInt()?.and(0xff) ?: DEFAULT_BUTTON_LEVEL)
            .coerceIn(1, buttonThresholds.size)

    fun parseHapticIntensityLevel(data: ByteArray): Int =
        (data.firstOrNull()?.toInt()?.and(0xff) ?: DEFAULT_HAPTIC_INTENSITY_LEVEL)
            .coerceIn(0, MAX_HAPTIC_INTENSITY_LEVEL)

    fun parseHapticOutput(data: ByteArray): HapticCommand {
        val padded = data.copyOf(HAPTIC_OUTPUT_REPORT_LENGTH)
        val ordinal = padded[0].toInt() and 0xff
        val intensity = (padded[1].toInt() and 0xff)
            .coerceIn(0, MAX_HAPTIC_INTENSITY_LEVEL)
        val repeatCount = (padded[2].toInt() and 0xff).coerceIn(0, 5)
        val retriggerMs = readUnsignedShort(padded, 3)
        val cutoffMs = readUnsignedShort(padded, 5)
        return HapticCommand(
            waveform = HapticWaveform.fromOrdinal(ordinal),
            intensityLevel = intensity,
            repeatCount = repeatCount,
            retriggerPeriodMs = retriggerMs,
            cutoffTimeMs = cutoffMs,
        )
    }

    fun encodeTouchFrame(
        frame: PtpTouchFrame,
        profile: PtpReportProfile = PtpReportProfile.FULL,
    ): ByteArray {
        val compact = profile == PtpReportProfile.COMPACT
        val maxContacts = if (compact) COMPACT_MAX_CONTACTS else MAX_CONTACTS
        val contactSize = if (compact) 5 else 8
        val report = ByteArray(
            if (compact) COMPACT_TOUCHPAD_REPORT_LENGTH else TOUCHPAD_REPORT_LENGTH,
        )
        val contacts = frame.contacts.take(maxContacts)
        contacts.forEachIndexed { slot, contact ->
            val offset = slot * contactSize
            val contactId = contact.contactId.coerceIn(0, maxContacts - 1)
            report[offset] =
                ((if (contact.confidence) 0x01 else 0) or
                    (if (contact.tip) 0x02 else 0) or
                    (contactId shl 2)).toByte()
            writeUnsignedShort(report, offset + 1, scaleUnit(contact.normalizedX, 4095))
            writeUnsignedShort(report, offset + 3, scaleUnit(contact.normalizedY, 4095))
            if (!compact) {
                report[offset + 5] = scaleUnit(contact.normalizedWidth, 50).toByte()
                report[offset + 6] = scaleUnit(contact.normalizedHeight, 50).toByte()
                report[offset + 7] = scaleUnit(contact.normalizedPressure, 100).toByte()
            }
        }
        val scanTimeOffset = maxContacts * contactSize
        writeUnsignedShort(report, scanTimeOffset, frame.scanTime and 0xffff)
        report[scanTimeOffset + 2] = contacts.size.toByte()
        report[scanTimeOffset + 3] = (frame.buttonMask and 0x01).toByte()
        return report
    }

    fun releaseFrame(
        contacts: List<PtpContactInput>,
        scanTime: Int,
    ): PtpTouchFrame =
        PtpTouchFrame(
            scanTime = scanTime,
            buttonMask = 0,
            contacts =
                contacts.take(MAX_CONTACTS).map {
                    it.copy(
                        tip = false,
                        normalizedWidth = 0f,
                        normalizedHeight = 0f,
                        normalizedPressure = 0f,
                    )
                },
        )

    fun deviceCapabilities(contactCount: Int = MAX_CONTACTS): ByteArray =
        byteArrayOf(contactCount.coerceIn(1, MAX_CONTACTS).toByte())

    fun legacyMouseDescriptor(): ByteArray =
        byteArrayOf(
            0x05, 0x01, // Generic Desktop
            0x09, 0x02, // Mouse
            0xA1.toByte(), 0x01, // Application
            0x09, 0x01, // Pointer
            0xA1.toByte(), 0x00, // Physical
            0x05, 0x09, // Button
            0x19, 0x01,
            0x29, 0x03,
            0x15, 0x00,
            0x25, 0x01,
            0x95.toByte(), 0x03,
            0x75, 0x01,
            0x81.toByte(), 0x02,
            0x95.toByte(), 0x01,
            0x75, 0x05,
            0x81.toByte(), 0x03,
            0x05, 0x01,
            0x09, 0x30,
            0x09, 0x31,
            0x09, 0x38,
            0x15, 0x81.toByte(),
            0x25, 0x7F,
            0x75, 0x08,
            0x95.toByte(), 0x03,
            0x81.toByte(), 0x06,
            0xC0.toByte(),
            0xC0.toByte(),
        )

    fun hapticWaveformInfo(): ByteArray {
        val report = ByteArray(HAPTIC_WAVEFORM_INFO_REPORT_LENGTH)
        hostWaveforms.forEachIndexed { index, waveform ->
            writeUnsignedShort(report, index * 2, waveform.usageId)
            report[18 + index] = waveform.durationMs.toByte()
        }
        return report
    }

    fun placeholderCertificationBlob(): ByteArray {
        val blob =
            (
                "fc28fe8440cb9a870dbe573cb6700988" +
                    "07972d2be33834b66cedb0f7e59cf6c2" +
                    "2e841be8b45178431f284b7c2d53affc" +
                    "47701b596f7443c4f34718531aa2a171" +
                    "c7950e315521d3b51ee90cbaecb88919" +
                    "3eb3af75819d53b94157f46d3925297c" +
                    "87d9b498457da7269c653b856889d73b" +
                    "bdff1467f22bf02a4154f0fd2c667cf8" +
                    "c08f331303f1d3c10b89d91b62cd51b7" +
                    "80b8af3a10c18a5be88a56f08caafa35" +
                    "e942c4d855c338cc2b535c6952d5c873" +
                    "02387c73b641e7ff05d82b799ae23460" +
                    "8fa3321f097862bc80e30fbd65200813" +
                    "c1e2ee532d867ea75ac5d37d98be3148" +
                    "1ffbdaafa2a86a89d6bff2d3322a9ae4" +
                    "cf17b7b8f4e13308248bc443a5e524c2"
            ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        check(blob.size == 256)
        return blob
    }

    private fun scaleUnit(value: Float, maximum: Int): Int =
        (value.coerceIn(0f, 1f) * maximum).roundToInt().coerceIn(0, maximum)

    private fun writeUnsignedShort(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value and 0xff).toByte()
        target[offset + 1] = ((value ushr 8) and 0xff).toByte()
    }

    private fun readUnsignedShort(source: ByteArray, offset: Int): Int =
        (source[offset].toInt() and 0xff) or
            ((source[offset + 1].toInt() and 0xff) shl 8)
}

class PrecisionTouchpadDescriptor(
    panelWidthMm: Float,
    panelHeightMm: Float,
    private val supportsHaptics: Boolean,
) {
    private val xPhysical =
        (panelWidthMm.coerceIn(30f, 400f) / 25.4f * 100f)
            .roundToInt()
            .coerceIn(60, 2000)
    private val yPhysical =
        (panelHeightMm.coerceIn(30f, 400f) / 25.4f * 100f)
            .roundToInt()
            .coerceIn(60, 2000)
    fun plan(): PtpDescriptorPlan =
        planWithBudget(PrecisionTouchpadProtocol.CLASSIC_HID_DESCRIPTOR_BUDGET)

    internal fun planWithBudget(maxDescriptorLength: Int): PtpDescriptorPlan {
        val full = buildFull()
        if (full.size <= maxDescriptorLength) {
            return PtpDescriptorPlan(
                descriptor = full,
                kind = PtpDescriptorKind.FULL,
                maxContacts = PrecisionTouchpadProtocol.MAX_CONTACTS,
                reportProfile = PtpReportProfile.FULL,
            )
        }

        val compact = buildCompact()
        if (compact.size <= maxDescriptorLength) {
            return PtpDescriptorPlan(
                descriptor = compact,
                kind = PtpDescriptorKind.COMPACT,
                maxContacts = PrecisionTouchpadProtocol.COMPACT_MAX_CONTACTS,
                reportProfile = PtpReportProfile.COMPACT,
            )
        }

        return PtpDescriptorPlan(
            descriptor = PrecisionTouchpadProtocol.legacyMouseDescriptor(),
            kind = PtpDescriptorKind.MOUSE_FALLBACK,
            maxContacts = 0,
            reportProfile = null,
        )
    }

    fun build(): ByteArray = plan().descriptor

    internal fun buildCompactDescriptor(): ByteArray = buildCompact()

    private fun buildFull(): ByteArray {
        val bytes = ArrayList<Byte>(900)
        bytes.addAll(
            bytes(
                0x05, 0x0D, // Digitizers
                0x09, 0x05, // Touch Pad
                0xA1, 0x01, // Application collection
                0x85, PtpReportIds.TOUCHPAD,
            ),
        )
        repeat(PrecisionTouchpadProtocol.MAX_CONTACTS) {
            bytes.addAll(contactCollection())
        }
        bytes.addAll(
            bytes(
                0x05, 0x0D,
                0x55, 0x0C, // Unit exponent -4 for 100us scan time
                0x66, 0x01, 0x10, // Seconds
                0x47, 0xFF, 0xFF, 0x00, 0x00,
                0x27, 0xFF, 0xFF, 0x00, 0x00,
                0x75, 0x10,
                0x95, 0x01,
                0x09, 0x56, // Scan Time
                0x81, 0x02,
                0x15, 0x00,
                0x25, 0x7F,
                0x09, 0x54, // Contact Count
                0x75, 0x08,
                0x95, 0x01,
                0x81, 0x02,
                0x05, 0x09,
                0x09, 0x01, // Button 1
                0x15, 0x00,
                0x25, 0x01,
                0x75, 0x01,
                0x95, 0x01,
                0x81, 0x02,
                0x95, 0x07,
                0x81, 0x03,
                0x05, 0x0D,
                0x85, PtpReportIds.DEVICE_CAPABILITIES,
                0x09, 0x55, // Contact Count Maximum
                0x09, 0x59, // Pad Type (ClickPad = 0)
                0x75, 0x04,
                0x95, 0x02,
                0x25, 0x0F,
                0xB1, 0x02,
                0x06, 0x00, 0xFF,
                0x85, PtpReportIds.CERTIFICATION,
                0x09, 0xC5,
                0x15, 0x00,
                0x26, 0xFF, 0x00,
                0x75, 0x08,
                0x96, 0x00, 0x01,
                0xB1, 0x02,
                0x05, 0x0D,
                0x85, PtpReportIds.LATENCY_MODE,
                0x09, 0x60,
                0x15, 0x00,
                0x25, 0x01,
                0x75, 0x01,
                0x95, 0x01,
                0xB1, 0x02,
                0x95, 0x07,
                0xB1, 0x03,
                0x85, PtpReportIds.BUTTON_PRESS_THRESHOLD,
                0x09, 0xB0,
                0x35, 0x6E,
                0x46, 0xBE, 0x00,
                0x66, 0x01, 0x01,
                0x55, 0x00,
                0x15, 0x01,
                0x25, 0x03,
                0x75, 0x02,
                0x95, 0x01,
                0xB1, 0x02,
                0x75, 0x08,
                0xB1, 0x03,
            ),
        )
        if (supportsHaptics) {
            bytes.addAll(hapticsCollection())
        }
        bytes.addAll(bytes(0xC0)) // End Touch Pad
        bytes.addAll(configurationCollection())
        bytes.addAll(mouseCollection())
        return bytes.toByteArray().also {
            check(it.size <= PrecisionTouchpadProtocol.ANDROID_DESCRIPTOR_ARGUMENT_LIMIT)
        }
    }

    private fun buildCompact(): ByteArray {
        val bytes = ArrayList<Byte>(PrecisionTouchpadProtocol.CLASSIC_HID_DESCRIPTOR_BUDGET)
        bytes.addAll(
            bytes(
                0x05, 0x0D,
                0x09, 0x05,
                0xA1, 0x01,
                0x85, PtpReportIds.TOUCHPAD,
                0x05, 0x01,
                0x75, 0x10,
                0x55, 0x0E,
                0x65, 0x13,
                0x05, 0x0D,
            ),
        )
        repeat(PrecisionTouchpadProtocol.COMPACT_MAX_CONTACTS) {
            bytes.addAll(compactContactCollection())
        }
        bytes.addAll(
            bytes(
                0x55, 0x0C,
                0x66, 0x01, 0x10,
                0x47, 0xFF, 0xFF, 0x00, 0x00,
                0x27, 0xFF, 0xFF, 0x00, 0x00,
                0x75, 0x10,
                0x95, 0x01,
                0x09, 0x56,
                0x81, 0x02,
                0x25, 0x7F,
                0x09, 0x54,
                0x75, 0x08,
                0x95, 0x01,
                0x81, 0x02,
                0x05, 0x09,
                0x09, 0x01,
                0x09, 0x02,
                0x09, 0x03,
                0x25, 0x01,
                0x75, 0x01,
                0x95, 0x03,
                0x81, 0x02,
                0x95, 0x05,
                0x81, 0x03,
                0x05, 0x0D,
                0x85, PtpReportIds.DEVICE_CAPABILITIES,
                0x09, 0x55,
                0x09, 0x59,
                0x75, 0x04,
                0x95, 0x02,
                0x25, 0x0F,
                0xB1, 0x02,
                0x06, 0x00, 0xFF,
                0x85, PtpReportIds.CERTIFICATION,
                0x09, 0xC5,
                0x15, 0x00,
                0x26, 0xFF, 0x00,
                0x75, 0x08,
                0x96, 0x00, 0x01,
                0xB1, 0x02,
                0xC0,
            ),
        )
        bytes.addAll(compactConfigurationCollection())
        return bytes.toByteArray()
    }

    private fun compactContactCollection(): List<Byte> {
        val collection =
            bytes(
            0x09, 0x22,
            0xA1, 0x02,
            0x25, 0x01,
            0x09, 0x47,
            0x09, 0x42,
            0x95, 0x02,
            0x75, 0x01,
            0x81, 0x02,
            0x25, 0x02,
            0x09, 0x51,
            0x75, 0x02,
            0x95, 0x01,
            0x81, 0x02,
            // Four padding bits complete the five-byte contact record.
            // Use one four-bit field so the following count stays at one.
            0x95, 0x01,
            0x75, 0x04,
            0x81, 0x03,
            0x05, 0x01,
            0x26, 0xFF, 0x0F,
            0x09, 0x30,
            // The Contact Identifier changed Report Size to two bits.
            // X and Y must be restored to the 16 bits encoded on Android.
            0x75, 0x10,
            0x46,
            ).toMutableList()
        writeUnsignedShort(collection, xPhysical)
        collection.addAll(
            bytes(
                0x95, 0x01,
                0x81, 0x02,
                0x46,
            ),
        )
        writeUnsignedShort(collection, yPhysical)
        collection.addAll(
            bytes(
                0x09, 0x31,
                0x81, 0x02,
                0x05, 0x0D,
                0xC0,
            ),
        )
        return collection
    }

    private fun compactConfigurationCollection(): List<Byte> =
        bytes(
            0x05, 0x0D,
            0x09, 0x0E,
            0xA1, 0x01,
            0x85, PtpReportIds.CONFIGURATION,
            0x09, 0x22,
            0xA1, 0x02,
            0x09, 0x52,
            0x15, 0x00,
            0x25, 0x0A,
            0x75, 0x08,
            0x95, 0x01,
            0xB1, 0x02,
            0xC0,
            0x09, 0x22,
            0xA1, 0x00,
            0x85, PtpReportIds.SELECTIVE_REPORTING,
            0x09, 0x57,
            0x09, 0x58,
            0x25, 0x01,
            0x75, 0x01,
            0x95, 0x02,
            0xB1, 0x02,
            0x95, 0x06,
            0xB1, 0x03,
            0xC0,
            0xC0,
        )

    private fun contactCollection(): List<Byte> {
        val collection =
            ArrayList<Byte>(100)
        collection.addAll(
            bytes(
                0x09, 0x22, // Finger
                0xA1, 0x02, // Logical collection
                0x15, 0x00,
                0x25, 0x01,
                0x09, 0x47, // Confidence
                0x09, 0x42, // Tip Switch
                0x95, 0x02,
                0x75, 0x01,
                0x81, 0x02,
                0x15, 0x00,
                0x25, 0x04,
                0x09, 0x51, // Contact Identifier
                0x95, 0x01,
                0x75, 0x03,
                0x81, 0x02,
                0x95, 0x03,
                0x75, 0x01,
                0x81, 0x03,
                0x05, 0x01,
                0x15, 0x00,
                0x26, 0xFF, 0x0F,
                0x75, 0x10,
                0x55, 0x0E, // Unit exponent -2 (hundredths of inch)
                0x65, 0x13, // English linear, inch
                0x09, 0x30,
                0x35, 0x00,
                0x46,
            ),
        )
        writeUnsignedShort(collection, xPhysical)
        collection.addAll(
            bytes(
                0x95, 0x01,
                0x81, 0x02,
                0x09, 0x31,
                0x46,
            ),
        )
        writeUnsignedShort(collection, yPhysical)
        collection.addAll(
            bytes(
                0x81, 0x02,
                0x05, 0x0D,
                0x55, 0x00,
                0x65, 0x00,
                0x15, 0x00,
                0x25, 0x64,
                0x09, 0x30, // Tip Pressure
                0x75, 0x08,
                0x95, 0x01,
                0x81, 0x02,
                0x65, 0x11, // SI Linear
                0x55, 0x0D, // Millimetres
                0x35, 0x00,
                0x25, 0x32,
                0x46, 0x32, 0x00,
                0x09, 0x48, // Width
                0x95, 0x01,
                0x75, 0x08,
                0x81, 0x02,
                0x09, 0x49, // Height
                0x81, 0x02,
                0xC0,
            ),
        )
        return collection
    }

    private fun configurationCollection(): List<Byte> =
        bytes(
            0x05, 0x0D,
            0x09, 0x0E, // Configuration
            0xA1, 0x01,
            0x85, PtpReportIds.CONFIGURATION,
            0x35, 0x00,
            0x45, 0x00,
            0x65, 0x00,
            0x55, 0x00,
            0x09, 0x22,
            0xA1, 0x02,
            0x09, 0x52, // Input Mode
            0x15, 0x00,
            0x25, 0x0A,
            0x75, 0x08,
            0x95, 0x01,
            0xB1, 0x02,
            0xC0,
            0x09, 0x22,
            0xA1, 0x00,
            0x85, PtpReportIds.SELECTIVE_REPORTING,
            0x09, 0x57, // Surface Switch
            0x09, 0x58, // Button Switch
            0x15, 0x00,
            0x25, 0x01,
            0x75, 0x01,
            0x95, 0x02,
            0xB1, 0x02,
            0x95, 0x06,
            0xB1, 0x03,
            0xC0,
            0xC0,
        )

    private fun hapticsCollection(): List<Byte> =
        bytes(
            0x85, PtpReportIds.HAPTIC_INTENSITY,
            0x05, 0x0E,
            0x09, 0x01,
            0xA1, 0x02,
            0x09, 0x23,
            0x35, 0x00,
            0x45, 0x00,
            0x65, 0x00,
            0x55, 0x00,
            0x15, 0x00,
            0x25, PrecisionTouchpadProtocol.MAX_HAPTIC_INTENSITY_LEVEL,
            0x75, 0x08,
            0x95, 0x01,
            0xB1, 0x02,
            0xC0,
            0x85, PtpReportIds.HAPTIC_WAVEFORM_INFO,
            0x05, 0x0E,
            0x09, 0x01,
            0xA1, 0x02,
            0x09, 0x10,
            0xA1, 0x02,
            0x05, 0x0A,
            0x19, 0x03,
            0x29, 0x0B,
            0x35, 0x00,
            0x45, 0x00,
            0x65, 0x00,
            0x55, 0x00,
            0x15, 0x00,
            0x26, 0xFF, 0x2F,
            0x95, 0x09,
            0x75, 0x10,
            0xB1, 0x02,
            0xC0,
            0x05, 0x0E,
            0x09, 0x11,
            0xA1, 0x02,
            0x05, 0x0A,
            0x19, 0x03,
            0x29, 0x0B,
            0x35, 0x00,
            0x45, 0x64,
            0x66, 0x01, 0x10,
            0x55, 0x0D,
            0x15, 0x00,
            0x25, 0x64,
            0x95, 0x09,
            0x75, 0x08,
            0xB1, 0x02,
            0xC0,
            0xC0,
            0x85, PtpReportIds.HAPTIC_OUTPUT,
            0x05, 0x0E,
            0x09, 0x01,
            0xA1, 0x02,
            0x35, 0x00,
            0x45, 0x00,
            0x65, 0x00,
            0x55, 0x00,
            0x09, 0x21,
            0x15, 0x01,
            0x25, 0x0B,
            0x75, 0x08,
            0x95, 0x01,
            0x91, 0x02,
            0x09, 0x23,
            0x15, 0x00,
            0x25, 0x04,
            0x91, 0x02,
            0x09, 0x24,
            0x15, 0x00,
            0x25, 0x05,
            0x91, 0x02,
            0x09, 0x25,
            0x35, 0x00,
            0x46, 0xE8, 0x03,
            0x66, 0x01, 0x10,
            0x55, 0x0D,
            0x15, 0x00,
            0x26, 0xE8, 0x03,
            0x75, 0x10,
            0x91, 0x02,
            0x09, 0x28,
            0x16, 0xE8, 0x03,
            0x26, 0x88, 0x13,
            0x36, 0xE8, 0x03,
            0x46, 0x88, 0x13,
            0x66, 0x01, 0x10,
            0x55, 0x0D,
            0x91, 0x02,
            0xC0,
        )

    private fun mouseCollection(): List<Byte> =
        bytes(
            0x05, 0x01,
            0x09, 0x02,
            0xA1, 0x01,
            0x85, PtpReportIds.MOUSE,
            0x09, 0x01,
            0xA1, 0x00,
            0x05, 0x09,
            0x19, 0x01,
            0x29, 0x03,
            0x15, 0x00,
            0x25, 0x01,
            0x95, 0x03,
            0x75, 0x01,
            0x81, 0x02,
            0x95, 0x01,
            0x75, 0x05,
            0x81, 0x03,
            0x05, 0x01,
            0x35, 0x00,
            0x45, 0x00,
            0x65, 0x00,
            0x55, 0x00,
            0x09, 0x30,
            0x09, 0x31,
            0x09, 0x38,
            0x15, 0x81,
            0x25, 0x7F,
            0x75, 0x08,
            0x95, 0x03,
            0x81, 0x06,
            0xC0,
            0xC0,
        )

    private fun bytes(vararg values: Int): List<Byte> =
        values.map { it.toByte() }

    private fun writeUnsignedShort(target: MutableList<Byte>, value: Int) {
        target.add((value and 0xff).toByte())
        target.add(((value ushr 8) and 0xff).toByte())
    }
}
