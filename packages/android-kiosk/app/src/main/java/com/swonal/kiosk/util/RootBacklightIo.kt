package com.swonal.kiosk.util

import java.io.File

/**
 * [BacklightIo] through `su` ([BoundedShell], bounded by [BacklightOffPolicy.ROOT_TIMEOUT_MS]) and
 * plain file reads. Each method is one `su -c` call. Commands refuse to run unless they are uid 0.
 *
 * A timed-out `su` isn't cancelled: Magisk may still run the command later (see [BoundedShell]).
 * So the zero write carries a deadline ([BacklightOffPolicy.ZERO_WRITE_DEADLINE_MS] after it is
 * sent, on the `/proc/uptime` clock that the root shell reads too) and writes nothing when it runs
 * later than that. A zero write has therefore either landed before its `su` times out or never
 * lands, except in a shell that stalls between that check and the write. Whatever is left is
 * caught by the awake watchdog ([BacklightOff.watch]), which reads the node with [readDirect].
 *
 * No android.* imports; the command builders and parsers are unit tested.
 */
class RootBacklightIo(
    private val su: (String) -> BoundedShell.Result = { BoundedShell.su(it, BacklightOffPolicy.ROOT_TIMEOUT_MS) },
    private val readFile: (String) -> String = { File(it).readText() },
    private val listDir: (String) -> List<String>? = { File(it).list()?.toList() }
) : BacklightIo {

    override fun listNodes(): List<BacklightNode>? = parseListing(su(listCommand()))

    override fun writeZero(path: String): BacklightWrite? {
        // Without the clock there is no deadline: don't send a zero write that could land late.
        val now = runCatching { parseUptimeTenths(readFile(UPTIME)) }.getOrNull() ?: return null
        val cmd = writeZeroCommand(path, now + BacklightOffPolicy.ZERO_WRITE_DEADLINE_MS / 100) ?: return null
        return parseWrite(su(cmd))
    }

    override fun restoreIfZero(path: String, value: Int): Int? {
        val cmd = restoreCommand(path, value) ?: return null
        return parseRestore(su(cmd))
    }

    override fun readDirect(path: String): Int? =
        runCatching { readFile(path).trim().toIntOrNull() }.getOrNull()

    /** The LED backlight, then `/sys/class/backlight/<name>/brightness` in name order (the shell glob's order). */
    override fun listDirect(): List<BacklightNode> {
        val classNodes = runCatching { listDir(BACKLIGHT_CLASS_DIR) }.getOrNull().orEmpty()
            .sorted().map { "$BACKLIGHT_CLASS_DIR/$it/brightness" }
        return (listOf(BacklightOffPolicy.LED_BACKLIGHT) + classNodes).mapNotNull { path ->
            readDirect(path)?.let { BacklightNode(path, it, null) }
        }
    }

    companion object {
        private const val TAG = "SWBL"
        private const val END = "${TAG}_END"
        private const val UPTIME = "/proc/uptime"
        private const val BACKLIGHT_CLASS_DIR = "/sys/class/backlight"
        private const val ROOT_GUARD = "if [ \"\$(id -u)\" != \"0\" ]; then echo SWBL_NOT_ROOT; exit 2; fi; "

        /** Lists each existing candidate as `SWBL|path|value|max`, then `SWBL_END`. */
        fun listCommand(): String =
            ROOT_GUARD +
                "for f in ${BacklightOffPolicy.CANDIDATES.joinToString(" ")}; do " +
                "[ -f \"\$f\" ] || continue; " +
                "echo \"$TAG|\$f|\$(cat \"\$f\" 2>/dev/null)|\$(cat \"\${f%/brightness}/max_brightness\" 2>/dev/null)\"; " +
                "done; echo $END"

        /**
         * `SWBL|before|after`. Writes 0 only while `/proc/uptime` (in tenths of a second: Android 6's
         * mksh compares 32-bit numbers, which in tenths lasts 6.8 years of uptime) is at most
         * [deadlineTenths]; later (or with no readable clock) it prints `SWBL_LATE`, exits 3 and
         * writes nothing. The check sits right before the write, with only shell builtins between.
         * Null for a path that isn't a safe sysfs brightness file.
         */
        fun writeZeroCommand(path: String, deadlineTenths: Long): String? {
            if (!isSafePath(path)) return null
            return ROOT_GUARD +
                "f='$path'; b=\$(cat \"\$f\" 2>/dev/null); " +
                "read u r < $UPTIME; d=\${u#*.}; u=\${u%.*}\${d%?}; " +
                "if [ \"\$u\" -le $deadlineTenths ] 2>/dev/null; then echo 0 > \"\$f\"; " +
                "echo \"$TAG|\$b|\$(cat \"\$f\" 2>/dev/null)\"; " +
                "else echo ${TAG}_LATE; exit 3; fi"
        }

        /** `/proc/uptime` ("12345.67 ...") in tenths of a second, as the shell computes it; else null. */
        fun parseUptimeTenths(text: String): Long? {
            val first = text.trim().substringBefore(' ')
            val frac = first.substringAfter('.', "")
            if (frac.length != 2) return null
            return (first.substringBefore('.') + frac[0]).toLongOrNull()
        }

        /** Writes [value] only if the node reads 0; prints `SWBL|now`. */
        fun restoreCommand(path: String, value: Int): String? {
            if (!isSafePath(path) || value <= 0) return null
            return ROOT_GUARD +
                "f='$path'; if [ \"\$(cat \"\$f\" 2>/dev/null)\" = 0 ]; then echo $value > \"\$f\"; fi; " +
                "echo \"$TAG|\$(cat \"\$f\" 2>/dev/null)\""
        }

        /** Only `/sys/class/...` brightness files with plain characters, so quoting can't break. */
        fun isSafePath(path: String): Boolean =
            path.startsWith("/sys/class/") && path.endsWith("/brightness") &&
                !path.contains("..") &&
                path.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "/_-.:" }

        fun parseListing(result: BoundedShell.Result): List<BacklightNode>? {
            if (!result.isSuccess) return null
            val lines = result.stdout.lines().map { it.trim() }
            if (END !in lines) return null
            return lines.filter { it.startsWith("$TAG|") }.mapNotNull { line ->
                val parts = line.split('|')
                if (parts.size != 4 || parts[1].isEmpty()) null
                else BacklightNode(parts[1], parts[2].trim().toIntOrNull(), parts[3].trim().toIntOrNull())
            }
        }

        fun parseWrite(result: BoundedShell.Result): BacklightWrite? {
            if (!result.isSuccess) return null
            val parts = result.stdout.lines().map { it.trim() }.lastOrNull { it.startsWith("$TAG|") }
                ?.split('|') ?: return null
            if (parts.size != 3) return null
            return BacklightWrite(parts[1].trim().toIntOrNull(), parts[2].trim().toIntOrNull())
        }

        fun parseRestore(result: BoundedShell.Result): Int? {
            if (!result.isSuccess) return null
            val parts = result.stdout.lines().map { it.trim() }.lastOrNull { it.startsWith("$TAG|") }
                ?.split('|') ?: return null
            return if (parts.size == 2) parts[1].trim().toIntOrNull() else null
        }
    }
}
