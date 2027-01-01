package com.gohj99.wearnfc.runtime

/**
 * BakaSU v1.0.0 stores the default non-root profile separately from ksud features.
 * Only the profile default is changed here, never the kernel unmount switch.
 */
internal class BakaSuRepair(
    private val run: (String) -> SuResult,
    // null reads the setting. A write returns its verified value.
    private val defaultUmount: (Boolean?) -> Boolean,
) {
    class Unavailable : IllegalStateException()
    class RecoveryFailed(cause: Throwable) : IllegalStateException(cause)

    fun repair(): KsuNfcProfileFixResult {
        // Unsupported and managed features can also return exit code zero.
        val status = run("$CLI check selinux_hide")
        if (!status.success || status.stdout.trim() != "supported") throw Unavailable()
        val enabled = readHide()
        val saved = readSavedHide()
        val unmount = defaultUmount(null)
        if (enabled && saved == true && !unmount) return KsuNfcProfileFixResult(false)

        var profileAttempted = false
        var featureAttempted = false
        var saveAttempted = false
        try {
            if (!enabled) {
                featureAttempted = true
                setHide(true)
            }
            if (unmount) {
                profileAttempted = true
                check(!defaultUmount(false)) { "Default module profile did not change" }
            }
            if (saved != true) {
                saveAttempted = true
                execute("save")
            }
            check(readHide() && readSavedHide() == true && !defaultUmount(null)) {
                "BakaSU settings could not be verified"
            }
            return KsuNfcProfileFixResult(true)
        } catch (failure: Exception) {
            // Try both restorations even if the first fails. Do not report a partial fix as success.
            val profileRestored = !profileAttempted || runCatching { defaultUmount(unmount) }.getOrDefault(false)
            val featureRestored = runCatching {
                if (saveAttempted) {
                    val previous = saved ?: enabled
                    if (readHide() != previous) setHide(previous)
                    execute("save")
                    check(readSavedHide() == previous)
                }
                if ((featureAttempted || saveAttempted) && readHide() != enabled) setHide(enabled)
            }.isSuccess
            if (!profileRestored || !featureRestored) throw RecoveryFailed(failure)
            throw failure
        }
    }

    private fun setHide(enabled: Boolean) {
        val result = run("$CLI set selinux_hide ${if (enabled) 1 else 0}")
        // BakaSU reports EAGAIN when the flag is set but activation needs a reboot.
        val deferred = enabled && !result.timedOut && "os error 11" in result.stderr
        if (!result.success && !deferred) error(result.reason())
        check(readHide() == enabled) { "SELinux setting did not change" }
    }

    private fun readHide() = parseValue(execute("get selinux_hide"))

    private fun readSavedHide(): Boolean? {
        val output = execute("get selinux_hide --config")
        if (output.lineSequence().any { it.trim() == "Not set in config" }) return null
        return parseValue(output)
    }

    private fun parseValue(output: String): Boolean =
        when (output.lineSequence().map { it.trim() }.singleOrNull { it.startsWith("Value:") }) {
            "Value: 1" -> true
            "Value: 0" -> false
            else -> throw Unavailable()
        }

    private fun execute(args: String): String {
        val result = run("$CLI $args")
        check(result.success) { result.reason() }
        return result.stdout
    }

    private fun SuResult.reason() = stderr.ifBlank { stdout }.trim().ifBlank { "ksud ($exitCode)" }

    private companion object {
        const val CLI = "/data/adb/ksud feature"
    }
}
