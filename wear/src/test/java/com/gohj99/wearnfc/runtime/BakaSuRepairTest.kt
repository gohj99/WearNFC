package com.gohj99.wearnfc.runtime

import org.junit.Assert.*
import org.junit.Test

class BakaSuRepairTest {
    private class Device {
        var hide = false
        var saved: Boolean? = false
        var unmount = true
        var availability = "supported"
        var setResult = SuResult(0)
        var failSave = false
        var failRestore = false
        var ignoreProfileWrite = false
        val writes = mutableListOf<String>()

        private fun value(flag: Boolean?) = SuResult(0, if (flag == null) "Not set in config\n"
            else "Feature: selinux_hide (4)\nValue: ${if (flag) 1 else 0}\n")

        private fun run(command: String): SuResult {
            val args = command.removePrefix("/data/adb/ksud feature ")
            return when (args) {
                "check selinux_hide" -> SuResult(0, "$availability\n")
                "get selinux_hide" -> value(hide)
                "get selinux_hide --config" -> value(saved)
                "set selinux_hide 1", "set selinux_hide 0" -> {
                    writes += args
                    hide = args.endsWith('1')
                    if (hide) setResult else SuResult(0)
                }
                "save" -> {
                    writes += args
                    if (failSave) {
                        failSave = false
                        return SuResult(1, stderr = "save failed")
                    }
                    saved = hide
                    SuResult(0)
                }
                else -> error("Unexpected command $command")
            }
        }

        fun repair() = BakaSuRepair(::run) { requested ->
            if (requested != null) {
                check(!requested || !failRestore)
                writes += "default=$requested"
                if (!ignoreProfileWrite) unmount = requested
            }
            unmount
        }.repair()
    }

    @Test fun setsBothDefaultsAndSecondRunIsReadOnly() {
        val device = Device()
        assertTrue(device.repair().repaired)
        assertTrue(device.hide)
        assertEquals(true, device.saved)
        assertFalse(device.unmount)
        assertEquals(listOf("set selinux_hide 1", "default=false", "save"), device.writes)
        device.writes.clear()
        assertFalse(device.repair().repaired)
        assertTrue(device.writes.isEmpty())
    }

    @Test fun unsupportedOrManagedFeatureDoesNotChangeProfile() {
        for (status in listOf("managed", "forced", "unsupported", "")) {
            val device = Device().apply { availability = status }
            assertThrows(BakaSuRepair.Unavailable::class.java) { device.repair() }
            assertTrue(device.writes.isEmpty())
        }
    }

    @Test fun savesMissingConfigWithoutRewritingLiveSettings() {
        val device = Device().apply { hide = true; saved = null; unmount = false }
        assertTrue(device.repair().repaired)
        assertEquals(listOf("save"), device.writes)
    }

    @Test fun rebootRequiredIsAcceptedOnlyAfterReadback() {
        val device = Device().apply { setResult = SuResult(1, stderr = "Try again (os error 11)") }
        assertTrue(device.repair().repaired)
        assertEquals(true, device.saved)
    }

    @Test fun featureFailureRestoresLiveFlagWithoutChangingProfile() {
        val device = Device().apply { setResult = SuResult(1, stderr = "denied") }
        assertThrows(IllegalStateException::class.java) { device.repair() }
        assertFalse(device.hide)
        assertEquals(listOf("set selinux_hide 1", "set selinux_hide 0"), device.writes)
    }

    @Test fun failedProfileVerificationRollsBackFeature() {
        val device = Device().apply { ignoreProfileWrite = true }
        assertThrows(IllegalStateException::class.java) { device.repair() }
        assertFalse(device.hide)
        assertTrue(device.unmount)
        assertFalse("save" in device.writes)
    }

    @Test fun failedSaveRestoresBothSettings() {
        val device = Device().apply { failSave = true }
        assertEquals("save failed", assertThrows(IllegalStateException::class.java) { device.repair() }.message)
        assertFalse(device.hide)
        assertFalse(device.saved!!)
        assertTrue(device.unmount)
    }

    @Test fun rollbackFailureIsReportedAndOtherRestoreStillRuns() {
        val device = Device().apply { failSave = true; failRestore = true }
        assertThrows(BakaSuRepair.RecoveryFailed::class.java) { device.repair() }
        assertFalse(device.hide)
    }
}
