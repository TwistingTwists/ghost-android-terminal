package dev.local.ghostterm.runtime

import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Owned by PhononModel under its inference mutex. A null reply requests the C++ path.
 *
 *     Cold --[start]--> Ready(process) --[valid frame]--> Ready(same process)
 *       |                  |
 *       +--[failure]-------+--[timeout, invalid frame or EOF]--> Failed
 *     Ready --[cancel]--> Cold
 *     Ready or Failed --[hidden or deselected]--> Cold
 *
 * A cancellation handler kills only the process captured by that exchange. It must
 * be able to wake a blocked pipe read or write without taking the inference mutex.
 */
internal class PhononWorker(
    private val timeoutMillis: Long = 15_000,
    private val start: () -> Process,
) {
    private sealed interface Session {
        data object Cold : Session
        class Ready(val process: Process) : Session
        data object Failed : Session
    }

    private var session: Session = Session.Cold

    fun close() = reset(Session.Cold)

    private fun reset(next: Session) {
        val previous = session
        session = next
        if (previous is Session.Ready) previous.process.destroyForcibly()
    }

    fun preload(): Boolean {
        if (session === Session.Cold) {
            session = try {
                Session.Ready(start())
            } catch (_: IOException) {
                Session.Failed
            } catch (_: SecurityException) {
                Session.Failed
            }
        }
        return session is Session.Ready
    }

    suspend fun transcribe(pcm: ShortArray, sampleRate: Int, english: Boolean): String? {
        if (sampleRate != 16_000 || pcm.size !in 320..96_000) return null
        currentCoroutineContext().ensureActive()
        if (!preload()) return null
        val process = (session as? Session.Ready)?.process ?: return null
        val reply = try {
            withTimeoutOrNull(timeoutMillis) {
                suspendCancellableCoroutine<String> { result ->
                    result.invokeOnCancellation { process.destroyForcibly() }
                    try {
                        result.resume(exchange(process, pcm, english))
                    } catch (failure: IOException) {
                        result.resumeWithException(failure)
                    }
                }
            }
        } catch (cancel: CancellationException) {
            close()
            throw cancel
        } catch (_: IOException) {
            null
        }
        if (reply == null) reset(Session.Failed)
        currentCoroutineContext().ensureActive()
        return reply
    }

    private fun exchange(process: Process, pcm: ShortArray, english: Boolean): String {
        val request = ByteBuffer.allocate(5 + pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        request.putInt(pcm.size)
        request.put(if (english) 1.toByte() else 0.toByte())
        request.asShortBuffer().put(pcm)
        process.outputStream.write(request.array())
        process.outputStream.flush()
        val input = DataInputStream(process.inputStream)
        val length = Integer.reverseBytes(input.readInt())
        if (length !in 0..65_536) throw IOException("Invalid Phonon response length")
        val bytes = ByteArray(length)
        input.readFully(bytes)
        return bytes.decodeToString(throwOnInvalidSequence = true)
    }

    companion object {
        fun installed(libraryDirectory: String, modelDirectory: File) = PhononWorker {
            val executable = File(libraryDirectory, "libphonon_zig.so")
            ProcessBuilder(executable.absolutePath)
                .directory(modelDirectory)
                .redirectError(File("/dev/null"))
                .start()
        }
    }
}
