package dev.local.ghostterm.link

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dev.local.ghostterm.core.*
import dev.local.ghostterm.runtime.LocalShells
import dev.local.ghostterm.runtime.PhoneStorage
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

/** Opt-in only. Both disposable endpoints delay the first echo and then run cat.
 * Both paths use the Android terminal parser and wait for the published frame.
 */
internal suspend fun compareEcho(context: Context, link: RemoteTerminal, user: String) {
    require(user.matches(Regex("[A-Za-z0-9_][A-Za-z0-9_.-]*")))
    val root = File(context.cacheDir, "ghost-benchmark")
    val shells = LocalShells(context, { root }, PhoneStorage(context))
    val login = shells.command(Environment.Alpine, Mission.LoginShell)
    val ssh = listOf(
        "/usr/bin/ssh", "-T", "-F", "/dev/null", "-o", "BatchMode=yes",
        "-o", "StrictHostKeyChecking=yes", "-o", "UserKnownHostsFile=/root/known_hosts",
        "-o", "ConnectTimeout=5", "-i", "/root/client", "-p", "41893", "$user@10.0.2.2",
    )
    val shell = login.argv.lastIndexOf("-w")
    check(shell >= 0)
    val command = login.copy(argv = login.argv.take(shell + 2) +
        listOf("/bin/sh", "-c", "stty raw -echo && exec \"\$@\"", "sh") + ssh)
    val alpine = shells.open(command, Grid(96, 32))
    try {
        alpine.start { }
        measureEcho("AlpineSSH", alpine)
        link.send("stty raw -echo && printf 'BENCH-%s\\r\\n' READY && sleep 4.7 && exec cat\r".encodeToByteArray())
        measureEcho("GhostLink", link)
    } finally {
        alpine.close()
    }
}

private suspend fun measureEcho(label: String, session: TerminalSession) {
    withTimeout(12000) { session.frame.first { "BENCH-READY" in it.text() } }
    val times = mutableListOf<Long>()
    var expected = ""
    repeat(41) { index ->
        val key = "qzjvx"[index % 5]
        expected += key
        val start = SystemClock.elapsedRealtimeNanos()
        session.send(key.toString().encodeToByteArray())
        withTimeout(10000) { session.frame.first { expected in it.text() } }
        val us = (SystemClock.elapsedRealtimeNanos() - start) / 1000
        if (index == 0) {
            check(us > 3_000_000) { "No delayed first echo" }
            Log.i("LinkTest", "$label first echo $us us")
        } else times.add(us)
    }
    check(session.frame.value.text().lines().count { it.trim() == expected } == 1)
    times.sort()
    Log.i("LinkTest", "$label n=40 p50=${times[19]}us p95=${times[37]}us max=${times.last()}us")
}
