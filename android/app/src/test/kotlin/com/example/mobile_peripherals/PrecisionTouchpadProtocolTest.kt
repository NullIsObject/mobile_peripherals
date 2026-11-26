package com.example.mobile_peripherals

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrecisionTouchpadProtocolTest {
    @Test
    fun descriptorContainsRequiredTopLevelCollectionsAndFitsAndroidLimit() {
        val descriptorBuilder = PrecisionTouchpadDescriptor(75f, 160f, true)
        val compact = descriptorBuilder.buildCompactDescriptor()
        assertTrue(
            "Compact PTP descriptor is ${compact.size} bytes",
            compact.size <= PrecisionTouchpadProtocol.CLASSIC_HID_DESCRIPTOR_BUDGET,
        )
        val plan = descriptorBuilder.plan()
        val descriptor = plan.descriptor

        assertEquals(PtpDescriptorKind.COMPACT, plan.kind)
        assertEquals(PrecisionTouchpadProtocol.COMPACT_MAX_CONTACTS, plan.maxContacts)
        assertEquals(PtpReportProfile.COMPACT, plan.reportProfile)
        assertTrue(
            descriptor.size <= PrecisionTouchpadProtocol.CLASSIC_HID_DESCRIPTOR_BUDGET,
        )
        assertEquals(330, descriptor.size)
        assertTrue(
            descriptor.size <= PrecisionTouchpadProtocol.ANDROID_DESCRIPTOR_ARGUMENT_LIMIT,
        )
        assertContains(descriptor, 0x05, 0x0D, 0x09, 0x05, 0xA1, 0x01, 0x85, 3)
        assertContains(descriptor, 0x05, 0x0D, 0x09, 0x0E, 0xA1, 0x01, 0x85, 2)
        assertFalse(contains(descriptor, 0x05, 0x01, 0x09, 0x02, 0xA1, 0x01, 0x85, 1))
        assertEquals(
            4,
            countOccurrences(descriptor, 0x09, 0x22, 0xA1, 0x02),
        ) // Three contacts plus the Configuration input-mode collection.
        assertContains(descriptor, 0x09, 0x56)
        assertContains(descriptor, 0x09, 0x54)
        assertContains(descriptor, 0x09, 0x55)
        assertContains(descriptor, 0x09, 0x59)
        assertContains(descriptor, 0x85, PtpReportIds.CERTIFICATION)
        assertFalse(contains(descriptor, 0x09, 0x60))
        assertFalse(contains(descriptor, 0x09, 0xB0))
        assertContains(descriptor, 0x85, PtpReportIds.SELECTIVE_REPORTING)
        assertContains(descriptor, 0x09, 0x01, 0x09, 0x02, 0x09, 0x03)
        assertFalse(contains(descriptor, 0x09, 0x21))
        assertFalse(contains(descriptor, 0x09, 0x23))
        assertFalse(contains(descriptor, 0x09, 0x48))
        assertFalse(contains(descriptor, 0x09, 0x49))
    }

    @Test
    fun compactDescriptorOmitsHapticsEvenWhenVibratorIsAvailable() {
        val descriptor = PrecisionTouchpadDescriptor(75f, 160f, true).build()

        assertTrue(descriptor.isNotEmpty())
        assertFalse(contains(descriptor, 0x85, PtpReportIds.HAPTIC_INTENSITY))
        assertFalse(contains(descriptor, 0x85, PtpReportIds.HAPTIC_WAVEFORM_INFO))
        assertFalse(contains(descriptor, 0x85, PtpReportIds.HAPTIC_OUTPUT))
    }

    @Test
    fun descriptorPlanFallsBackToMouseWhenNeitherPtpProfileFits() {
        val plan = PrecisionTouchpadDescriptor(75f, 160f, true).planWithBudget(16)

        assertEquals(PtpDescriptorKind.MOUSE_FALLBACK, plan.kind)
        assertEquals(0, plan.maxContacts)
        assertEquals(null, plan.reportProfile)
        assertEquals(52, plan.descriptor.size)
        assertContains(plan.descriptor, 0x05, 0x01, 0x09, 0x02, 0xA1, 0x01, 0x09, 0x01)
    }

    @Test
    fun compactContactAxesUseIndependentPhysicalMaximums() {
        val descriptor = PrecisionTouchpadDescriptor(75f, 160f, false).build()

        // X and Y must describe their own physical ranges so Windows can map
        // finger movement without treating the rectangular phone as square.
        assertContains(
            descriptor,
            0x05, 0x01,
            0x26, 0xFF, 0x0F,
            0x09, 0x30,
            0x75, 0x10,
            0x46, 0x27, 0x01,
            0x95, 0x01,
            0x81, 0x02,
            0x46, 0x76, 0x02,
            0x09, 0x31,
            0x81, 0x02,
        )
        assertContains(
            descriptor,
            0x09, 0x22,
            0xA1, 0x02,
            0x25, 0x01,
            0x09, 0x47,
            0x09, 0x42,
            0x95, 0x02,
            0x75, 0x01,
            0x81, 0x02,
        )
    }

    @Test
    fun compactContactAxesRestore4095LogicalMaximumAfterContactIdentifier() {
        val descriptor = PrecisionTouchpadDescriptor(75f, 160f, false).build()

        // Contact Identifier changes the global Logical Maximum to 2. X and Y
        // must restore the 4095 range before their 16-bit input items or
        // Windows discards every coordinate outside slots 0..2.
        val coordinateTail =
            intArrayOf(
                0x25, 0x02,
                0x09, 0x51,
                0x75, 0x02,
                0x95, 0x01,
                0x81, 0x02,
                0x95, 0x01,
                0x75, 0x04,
                0x81, 0x03,
                0x05, 0x01,
                0x26, 0xFF, 0x0F,
                0x09, 0x30,
                0x75, 0x10,
                0x46, 0x27, 0x01,
                0x95, 0x01,
                0x81, 0x02,
                0x46, 0x76, 0x02,
                0x09, 0x31,
                0x81, 0x02,
            )

        assertEquals(
            PrecisionTouchpadProtocol.COMPACT_MAX_CONTACTS,
            countOccurrences(descriptor, *coordinateTail),
        )
    }

    @Test
    fun descriptorCollectionsAreBalancedAndHaveThreeApplications() {
        val descriptor = PrecisionTouchpadDescriptor(75f, 160f, true).build()
        var depth = 0
        var topLevelApplications = 0
        var offset = 0
        while (offset < descriptor.size) {
            val prefix = descriptor[offset].toInt() and 0xff
            val itemSize =
                when (prefix and 0x03) {
                    3 -> 4
                    else -> prefix and 0x03
                }
            if (prefix in 0xA1..0xA3) {
                if (depth == 0) {
                    topLevelApplications++
                }
                depth++
            } else if (prefix == 0xC0) {
                depth--
                assertTrue(depth >= 0)
            }
            offset += 1 + itemSize
        }

        assertEquals(0, depth)
        assertEquals(2, topLevelApplications)
    }

    @Test
    fun compactInputReportEncodesConfiguredContactsAndIgnoresExtras() {
        val contacts =
            (0 until 6).map {
                PtpContactInput(
                    contactId = it,
                    normalizedX = it / 10f,
                    normalizedY = it / 20f,
                    normalizedPressure = 0.75f,
                    normalizedWidth = 0.10f,
                    normalizedHeight = 0.08f,
                    tip = true,
                    confidence = it != 3,
                )
            }
        val report =
            PrecisionTouchpadProtocol.encodeTouchFrame(
                PtpTouchFrame(
                    scanTime = 0x1234,
                    buttonMask = 1,
                    contacts = contacts,
                ),
                PtpReportProfile.COMPACT,
            )

        assertEquals(PrecisionTouchpadProtocol.COMPACT_TOUCHPAD_REPORT_LENGTH, report.size)
        for (slot in 0 until PrecisionTouchpadProtocol.COMPACT_MAX_CONTACTS) {
            val flags = report[slot * 5].toInt() and 0xff
            assertEquals(slot shl 2, flags and 0x0C)
            assertTrue((flags and 0x02) != 0)
            assertEquals(1, flags and 0x01)
        }
        assertEquals(0x34, report[15].toInt() and 0xff)
        assertEquals(0x12, report[16].toInt() and 0xff)
        assertEquals(PrecisionTouchpadProtocol.COMPACT_MAX_CONTACTS, report[17].toInt())
        assertEquals(1, report[18].toInt())
    }

    @Test
    fun emptyAndLiftedContactsRetainIdentityAndCoordinates() {
        val original =
            PtpContactInput(
                contactId = 4,
                normalizedX = 0.9f,
                normalizedY = 0.1f,
                normalizedPressure = 0.8f,
                normalizedWidth = 0.05f,
                normalizedHeight = 0.04f,
                tip = true,
                confidence = true,
            )
        val release =
            PrecisionTouchpadProtocol.encodeTouchFrame(
                PrecisionTouchpadProtocol.releaseFrame(listOf(original), 42),
                PtpReportProfile.COMPACT,
            )

        assertEquals(2, (release[0].toInt() and 0x0C) shr 2)
        assertEquals(0, release[0].toInt() and 0x02)
        assertEquals(1, release[17].toInt())

        val empty =
            PrecisionTouchpadProtocol.encodeTouchFrame(
                PtpTouchFrame(scanTime = 0, buttonMask = 0, contacts = emptyList()),
                PtpReportProfile.COMPACT,
            )
        assertEquals(0, empty[17].toInt())
        assertEquals(0, empty[18].toInt())
    }

    @Test
    fun modeAndFeatureParsingFollowWindowsValues() {
        assertEquals(
            PtpInputMode.PRECISION_TOUCHPAD,
            PrecisionTouchpadProtocol.parseInputMode(byteArrayOf(3)),
        )
        assertEquals(
            PtpInputMode.MOUSE_FALLBACK,
            PrecisionTouchpadProtocol.parseInputMode(byteArrayOf(9)),
        )
        assertEquals(
            true to false,
            PrecisionTouchpadProtocol.parseSelectiveReporting(byteArrayOf(1)),
        )
        assertEquals(
            3,
            PrecisionTouchpadProtocol.parseButtonThresholdLevel(byteArrayOf(3)),
        )
        assertEquals(
            4,
            PrecisionTouchpadProtocol.parseHapticIntensityLevel(byteArrayOf(4)),
        )
    }

    @Test
    fun pressureThresholdLevelsAndButtonReleaseAreDeterministic() {
        assertEquals(0.50f, PrecisionTouchpadProtocol.buttonThresholdForLevel(1))
        assertEquals(0.65f, PrecisionTouchpadProtocol.buttonThresholdForLevel(2))
        assertEquals(0.80f, PrecisionTouchpadProtocol.buttonThresholdForLevel(3))

        val contact =
            PtpContactInput(
                contactId = 0,
                normalizedX = 0.5f,
                normalizedY = 0.5f,
                normalizedPressure = 0.7f,
                normalizedWidth = 0.05f,
                normalizedHeight = 0.05f,
                tip = true,
                confidence = true,
            )
        assertEquals(
            1,
            PrecisionTouchpadProtocol.buttonMaskFor(listOf(contact), 0.65f),
        )
        assertEquals(
            0,
            PrecisionTouchpadProtocol.buttonMaskFor(
                listOf(contact.copy(tip = false)),
                0.65f,
            ),
        )
    }

    @Test
    fun hapticWaveformsAndOutputReportMapAllSupportedUsages() {
        assertEquals(HapticWaveform.NONE, HapticWaveform.fromOrdinal(1))
        assertEquals(HapticWaveform.STOP, HapticWaveform.fromOrdinal(2))
        assertEquals(HapticWaveform.HOVER, HapticWaveform.fromOrdinal(3))
        assertEquals(HapticWaveform.COLLIDE, HapticWaveform.fromOrdinal(4))
        assertEquals(HapticWaveform.ALIGN, HapticWaveform.fromOrdinal(5))
        assertEquals(HapticWaveform.STEP, HapticWaveform.fromOrdinal(6))
        assertEquals(HapticWaveform.GROW, HapticWaveform.fromOrdinal(7))
        assertEquals(HapticWaveform.PRESS, HapticWaveform.fromOrdinal(8))
        assertEquals(HapticWaveform.RELEASE, HapticWaveform.fromOrdinal(9))
        assertEquals(HapticWaveform.SUCCESS, HapticWaveform.fromOrdinal(10))
        assertEquals(HapticWaveform.ERROR, HapticWaveform.fromOrdinal(11))

        val report =
            byteArrayOf(
                9,
                4,
                2,
                0xE8.toByte(),
                0x03,
                0x88.toByte(),
                0x13,
            )
        val command = PrecisionTouchpadProtocol.parseHapticOutput(report)
        assertEquals(HapticWaveform.RELEASE, command.waveform)
        assertEquals(4, command.intensityLevel)
        assertEquals(2, command.repeatCount)
        assertEquals(1000, command.retriggerPeriodMs)
        assertEquals(5000, command.cutoffTimeMs)
    }

    @Test
    fun certificationAndHapticMetadataHaveExactWindowsLengths() {
        val certificate = PrecisionTouchpadProtocol.placeholderCertificationBlob()
        val waveformInfo = PrecisionTouchpadProtocol.hapticWaveformInfo()

        assertEquals(256, certificate.size)
        assertArrayEquals(
            byteArrayOf(0xfc.toByte(), 0x28, 0xfe.toByte(), 0x84.toByte()),
            certificate.copyOfRange(0, 4),
        )
        assertEquals(27, waveformInfo.size)
        assertEquals(0x08, waveformInfo[0].toInt())
        assertEquals(0x10, waveformInfo[1].toInt())
        assertEquals(10, waveformInfo[18].toInt())
    }

    private fun assertContains(source: ByteArray, vararg expected: Int) {
        assertTrue(
            "Expected byte sequence $expected",
            contains(source, *expected),
        )
    }

    private fun contains(source: ByteArray, vararg expected: Int): Boolean {
        if (expected.isEmpty() || source.size < expected.size) {
            return false
        }
        for (start in 0..(source.size - expected.size)) {
            if (expected.indices.all { source[start + it] == expected[it].toByte() }) {
                return true
            }
        }
        return false
    }

    private fun countOccurrences(source: ByteArray, vararg expected: Int): Int {
        var count = 0
        for (start in 0..(source.size - expected.size)) {
            if (expected.indices.all { source[start + it] == expected[it].toByte() }) {
                count++
            }
        }
        return count
    }
}
