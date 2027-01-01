package com.gohj99.wearnfc.runtime

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

internal data class KsuNfcProfileFixResult(val repaired: Boolean)

internal object KsuNfcProfileFix {
    private const val HELPER_ASSET = "ksu_profile_helper"
    private val lock = Mutex()

    suspend fun repair(context: Context, uid: Int) = withHelper(context) { helper ->
        val fields = helper("repair $uid")
        check(fields["custom"] == "1" && fields["umount_modules"] == "0") {
            "The profile could not be verified after repair"
        }
        KsuNfcProfileFixResult(repaired = fields["changed"] == "1")
    }

    suspend fun repairBakaSu(context: Context) = withHelper(context) { helper ->
        BakaSuRepair(RootCommands::run) { requested ->
            val action = when (requested) {
                null -> "get"
                true -> "on"
                false -> "off"
            }
            when (helper("default-umount $action")["default_umount"]) {
                "0" -> false
                "1" -> true
                else -> error("Missing default module setting")
            }
        }.repair()
    }

    private suspend fun withHelper(
        context: Context,
        operation: ((String) -> Map<String, String>) -> KsuNfcProfileFixResult,
    ): KsuNfcProfileFixResult = lock.withLock {
        withContext(Dispatchers.IO) {
            val helper = extractHelper(context)
            operation { arguments -> runHelper(helper, arguments) }
        }
    }

    private fun extractHelper(context: Context): File {
        val abi = Build.SUPPORTED_ABIS.firstOrNull { it in SUPPORTED_ABIS }
            ?: throw IllegalStateException("No compatible profile helper for ${Build.SUPPORTED_ABIS.joinToString()}")
        val helper = File(context.filesDir, HELPER_ASSET)
        context.assets.open("$abi/$HELPER_ASSET").use { input ->
            helper.outputStream().use(input::copyTo)
        }

        return helper
    }

    private fun runHelper(helper: File, arguments: String): Map<String, String> {
        val sourcePath = shellQuote(helper.absolutePath)
        val command = """
            dir=$(mktemp -d /data/local/tmp/wearnfc.XXXXXXXX) || exit 1
            trap 'rm -f "${'$'}dir/helper"; rmdir "${'$'}dir"' EXIT
            cp $sourcePath "${'$'}dir/helper" && chmod 700 "${'$'}dir/helper" && "${'$'}dir/helper" $arguments
        """.trimIndent()
        val result = RootCommands.run(command)
        if (!result.success) {
            throw IllegalStateException(result.stderr.ifBlank { result.stdout }.ifBlank { "Root command failed (${result.exitCode})" }.trim())
        }

        return result.stdout.lineSequence().mapNotNull { line ->
            val separator = line.indexOf('=')
            if (separator <= 0) null else line.substring(0, separator) to line.substring(separator + 1)
        }.toMap()
    }

    private fun shellQuote(value: String): String = "'${value.replace("'", "'\\''")}'"

    private val SUPPORTED_ABIS = setOf("arm64-v8a", "armeabi-v7a", "x86_64")
}
