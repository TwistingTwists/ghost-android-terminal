package dev.local.ghostterm.runtime

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val MODEL_URL = "https://huggingface.co/d-s-b/cohere-nano-redux-1.58bit/resolve/" +
    "2631330c1dadf86fe153a32ca801e7b550dda504/cohere-nano-redux.bin"
private const val MODEL_HASH = "63585974246d9884d0b9a278f1b029e6545144af63441b7d3473ea9069ca532c"
private const val MODEL_BYTES = 175_184_448L
private const val VOCAB_SIZE = 16_384
private const val MAX_JSON_DEPTH = 128

private val EMPTY_PIECE = ByteArray(0)
private val SINGLE_BYTE_PIECES = Array(256) { byteArrayOf(it.toByte()) }

internal object ReduxNative {
    init { System.loadLibrary("redux_dotprod") }
    external fun open(path: String): Long
    external fun transcribe(handle: Long, pcm: FloatArray): IntArray
    external fun close(handle: Long)
}

/**
 * The pinned tokenizer uses SentencePiece space markers and UTF-8 byte fallback.
 *
 * Extracts only `"added_tokens"` (`id`, `special`) and `"model"."vocab"` directly from UTF-8 bytes
 * so `"merges"` and other metadata subtrees (~1.2 MB) are skipped without allocating strings or a
 * full DOM tree.
 */
internal class ReduxVocabulary(tokenizerJson: ByteArray) {
    constructor(tokenizerJson: String) : this(tokenizerJson.encodeToByteArray())

    private val pieces = arrayOfNulls<ByteArray>(VOCAB_SIZE)

    init {
        ReduxTokenizerScanner(tokenizerJson, pieces).parse()
    }

    fun decode(tokens: IntArray): String {
        val text = ByteArrayOutputStream()
        for (token in tokens) text.write(checkNotNull(pieces[token]))
        return text.toByteArray().decodeToString().trim()
    }
}

private class ReduxTokenizerScanner(
    private val input: ByteArray,
    private val pieces: Array<ByteArray?>,
) {
    private val special = BooleanArray(VOCAB_SIZE)
    private val keyBuffer = StringBuilder(64)
    private var pos = 0

    fun parse() {
        skipWhitespace()
        expect('{')
        skipWhitespace()
        var sawAddedTokens = false
        var sawVocab = false
        if (peek() == '}'.code) {
            pos++
        } else {
            while (true) {
                skipWhitespace()
                readStringTo(keyBuffer)
                skipWhitespace()
                expect(':')
                skipWhitespace()
                when {
                    keyEquals(keyBuffer, "added_tokens") -> {
                        parseAddedTokens()
                        sawAddedTokens = true
                    }
                    keyEquals(keyBuffer, "model") -> {
                        if (parseModel()) sawVocab = true
                    }
                    else -> skipValue(0)
                }
                skipWhitespace()
                when (next()) {
                    ','.code -> continue
                    '}'.code -> break
                    else -> fail("Expected ',' or '}' in tokenizer root object")
                }
            }
        }
        skipWhitespace()
        if (pos != input.size) fail("Unexpected trailing data at byte $pos")
        if (!sawAddedTokens) fail("Tokenizer JSON missing 'added_tokens'")
        if (!sawVocab) fail("Tokenizer JSON missing 'model.vocab'")
        // Handle `"added_tokens"` appearing after `"model"` in key order.
        for (id in special.indices) {
            if (special[id] && pieces[id] != null) pieces[id] = EMPTY_PIECE
        }
    }

    private fun parseAddedTokens() {
        expect('[')
        skipWhitespace()
        if (peek() == ']'.code) {
            pos++
            return
        }
        while (true) {
            skipWhitespace()
            expect('{')
            skipWhitespace()
            var hasId = false
            var id = 0
            var hasSpecial = false
            var isSpecial = false
            if (peek() == '}'.code) {
                pos++
            } else {
                while (true) {
                    skipWhitespace()
                    readStringTo(keyBuffer)
                    skipWhitespace()
                    expect(':')
                    skipWhitespace()
                    when {
                        keyEquals(keyBuffer, "id") -> {
                            id = readInt()
                            hasId = true
                        }
                        keyEquals(keyBuffer, "special") -> {
                            isSpecial = readBoolean()
                            hasSpecial = true
                        }
                        else -> skipValue(0)
                    }
                    skipWhitespace()
                    when (next()) {
                        ','.code -> continue
                        '}'.code -> break
                        else -> fail("Expected ',' or '}' in added_tokens entry")
                    }
                }
            }
            if (!hasId || !hasSpecial) fail("added_tokens entry missing 'id' or 'special'")
            if (isSpecial && id in special.indices) special[id] = true
            skipWhitespace()
            when (next()) {
                ','.code -> continue
                ']'.code -> break
                else -> fail("Expected ',' or ']' in added_tokens")
            }
        }
    }

    private fun parseModel(): Boolean {
        expect('{')
        skipWhitespace()
        var sawVocab = false
        if (peek() == '}'.code) {
            pos++
            return false
        }
        while (true) {
            skipWhitespace()
            readStringTo(keyBuffer)
            skipWhitespace()
            expect(':')
            skipWhitespace()
            if (keyEquals(keyBuffer, "vocab")) {
                parseVocab()
                sawVocab = true
            } else {
                skipValue(0)
            }
            skipWhitespace()
            when (next()) {
                ','.code -> continue
                '}'.code -> break
                else -> fail("Expected ',' or '}' in model object")
            }
        }
        return sawVocab
    }

    private fun parseVocab() {
        expect('{')
        skipWhitespace()
        if (peek() == '}'.code) {
            pos++
            return
        }
        while (true) {
            skipWhitespace()
            readStringTo(keyBuffer)
            skipWhitespace()
            expect(':')
            skipWhitespace()
            val id = readInt()
            if (id !in pieces.indices) fail("Vocab token id out of bounds: $id")
            pieces[id] = if (special[id]) EMPTY_PIECE else encodePiece(keyBuffer)
            skipWhitespace()
            when (next()) {
                ','.code -> continue
                '}'.code -> break
                else -> fail("Expected ',' or '}' in vocab object")
            }
        }
    }

    private fun encodePiece(piece: StringBuilder): ByteArray {
        val hexByte = parseByteToken(piece)
        if (hexByte >= 0) return SINGLE_BYTE_PIECES[hexByte]
        var ascii = true
        val len = piece.length
        for (i in 0 until len) {
            val ch = piece[i]
            if (ch == '▁') {
                piece.setCharAt(i, ' ')
            } else if (ch.code >= 0x80) {
                ascii = false
            }
        }
        if (ascii) {
            val out = ByteArray(len)
            for (i in 0 until len) out[i] = piece[i].code.toByte()
            return out
        }
        return piece.toString().encodeToByteArray()
    }

    private fun readStringTo(out: StringBuilder) {
        expect('"')
        out.setLength(0)
        while (pos < input.size) {
            val b = input[pos++].toInt() and 0xFF
            when {
                b == '"'.code -> return
                b == '\\'.code -> {
                    if (pos >= input.size) fail("Unterminated escape in string")
                    when (val esc = input[pos++].toInt() and 0xFF) {
                        '"'.code, '\\'.code, '/'.code -> out.append(esc.toChar())
                        'b'.code -> out.append('\b')
                        'f'.code -> out.append('\u000C')
                        'n'.code -> out.append('\n')
                        'r'.code -> out.append('\r')
                        't'.code -> out.append('\t')
                        'u'.code -> out.append(readHex4().toChar())
                        else -> fail("Invalid JSON escape '\\${esc.toChar()}' at byte ${pos - 1}")
                    }
                }
                b < 0x20 -> fail("Unescaped control character 0x${b.toString(16)} at byte ${pos - 1}")
                b < 0x80 -> out.append(b.toChar())
                else -> appendUtf8CodePoint(out, b)
            }
        }
        fail("Unterminated JSON string")
    }

    private fun appendUtf8CodePoint(out: StringBuilder, first: Int) {
        when {
            first in 0xC2..0xDF -> {
                val b1 = nextContinuation()
                val cp = ((first and 0x1F) shl 6) or (b1 and 0x3F)
                out.append(cp.toChar())
            }
            first in 0xE0..0xEF -> {
                val b1 = nextContinuation()
                val b2 = nextContinuation()
                val cp = ((first and 0x0F) shl 12) or ((b1 and 0x3F) shl 6) or (b2 and 0x3F)
                if (cp < 0x800 || cp in 0xD800..0xDFFF) fail("Invalid 3-byte UTF-8 sequence at byte $pos")
                out.append(cp.toChar())
            }
            first in 0xF0..0xF4 -> {
                val b1 = nextContinuation()
                val b2 = nextContinuation()
                val b3 = nextContinuation()
                val cp = ((first and 0x07) shl 18) or ((b1 and 0x3F) shl 12) or
                    ((b2 and 0x3F) shl 6) or (b3 and 0x3F)
                if (cp !in 0x10000..0x10FFFF) fail("Invalid 4-byte UTF-8 sequence at byte $pos")
                val adjusted = cp - 0x10000
                out.append((0xD800 + (adjusted ushr 10)).toChar())
                out.append((0xDC00 + (adjusted and 0x3FF)).toChar())
            }
            else -> fail("Invalid UTF-8 lead byte 0x${first.toString(16)} at byte ${pos - 1}")
        }
    }

    private fun nextContinuation(): Int {
        if (pos >= input.size) fail("Truncated UTF-8 sequence")
        val b = input[pos++].toInt() and 0xFF
        if ((b and 0xC0) != 0x80) fail("Invalid UTF-8 continuation byte 0x${b.toString(16)} at byte ${pos - 1}")
        return b
    }

    private fun skipValue(depth: Int) {
        if (depth > MAX_JSON_DEPTH) fail("JSON nesting exceeds $MAX_JSON_DEPTH")
        skipWhitespace()
        when (peek()) {
            '"'.code -> skipString()
            '{'.code -> skipObject(depth + 1)
            '['.code -> skipArray(depth + 1)
            't'.code -> expectLiteral("true")
            'f'.code -> expectLiteral("false")
            'n'.code -> expectLiteral("null")
            '-'.code, in '0'.code..'9'.code -> skipNumber()
            else -> fail("Unexpected JSON token at byte $pos")
        }
    }

    private fun skipObject(depth: Int) {
        expect('{')
        skipWhitespace()
        if (peek() == '}'.code) {
            pos++
            return
        }
        while (true) {
            skipWhitespace()
            skipString()
            skipWhitespace()
            expect(':')
            skipWhitespace()
            skipValue(depth)
            skipWhitespace()
            when (next()) {
                ','.code -> continue
                '}'.code -> return
                else -> fail("Expected ',' or '}' while skipping object")
            }
        }
    }

    private fun skipArray(depth: Int) {
        expect('[')
        skipWhitespace()
        if (peek() == ']'.code) {
            pos++
            return
        }
        while (true) {
            skipWhitespace()
            skipValue(depth)
            skipWhitespace()
            when (next()) {
                ','.code -> continue
                ']'.code -> return
                else -> fail("Expected ',' or ']' while skipping array")
            }
        }
    }

    private fun skipString() {
        expect('"')
        while (pos < input.size) {
            val b = input[pos++].toInt() and 0xFF
            when {
                b == '"'.code -> return
                b == '\\'.code -> {
                    if (pos >= input.size) fail("Unterminated escape while skipping string")
                    when (val esc = input[pos++].toInt() and 0xFF) {
                        '"'.code, '\\'.code, '/'.code, 'b'.code, 'f'.code, 'n'.code, 'r'.code, 't'.code -> Unit
                        'u'.code -> readHex4()
                        else -> fail("Invalid escape '\\${esc.toChar()}' at byte ${pos - 1}")
                    }
                }
                b < 0x20 -> fail("Unescaped control character 0x${b.toString(16)} at byte ${pos - 1}")
            }
        }
        fail("Unterminated JSON string")
    }

    private fun skipNumber() {
        if (peek() == '-'.code) pos++
        val first = next()
        if (first == '0'.code) {
            if (pos < input.size && isDigit(input[pos].toInt() and 0xFF)) {
                fail("Leading zero in JSON number at byte $pos")
            }
        } else if (first !in '1'.code..'9'.code) {
            fail("Invalid JSON number at byte ${pos - 1}")
        } else {
            while (pos < input.size && isDigit(input[pos].toInt() and 0xFF)) pos++
        }
        if (pos < input.size && input[pos] == '.'.code.toByte()) {
            pos++
            if (pos >= input.size || !isDigit(input[pos].toInt() and 0xFF)) fail("Invalid fraction in JSON number")
            while (pos < input.size && isDigit(input[pos].toInt() and 0xFF)) pos++
        }
        if (pos < input.size && (input[pos] == 'e'.code.toByte() || input[pos] == 'E'.code.toByte())) {
            pos++
            if (pos < input.size && (input[pos] == '+'.code.toByte() || input[pos] == '-'.code.toByte())) pos++
            if (pos >= input.size || !isDigit(input[pos].toInt() and 0xFF)) fail("Invalid exponent in JSON number")
            while (pos < input.size && isDigit(input[pos].toInt() and 0xFF)) pos++
        }
    }

    private fun readInt(): Int {
        var negative = false
        if (peek() == '-'.code) {
            negative = true
            pos++
        }
        val first = next()
        if (first !in '0'.code..'9'.code) fail("Expected integer at byte ${pos - 1}")
        var value = (first - '0'.code).toLong()
        if (first == '0'.code) {
            if (pos < input.size && isDigit(input[pos].toInt() and 0xFF)) {
                fail("Leading zero in integer at byte $pos")
            }
        } else {
            while (pos < input.size) {
                val b = input[pos].toInt() and 0xFF
                if (!isDigit(b)) break
                value = value * 10L + (b - '0'.code)
                if (value > Int.MAX_VALUE.toLong() + 1L) fail("Integer overflow at byte $pos")
                pos++
            }
        }
        val signed = if (negative) -value else value
        if (signed !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) fail("Integer out of range: $signed")
        return signed.toInt()
    }

    private fun readBoolean(): Boolean = when (peek()) {
        't'.code -> {
            expectLiteral("true")
            true
        }
        'f'.code -> {
            expectLiteral("false")
            false
        }
        else -> fail("Expected boolean at byte $pos")
    }

    private fun expectLiteral(literal: String) {
        if (pos + literal.length > input.size) fail("Unexpected EOF expecting '$literal'")
        for (i in literal.indices) {
            if (input[pos + i] != literal[i].code.toByte()) fail("Expected '$literal' at byte $pos")
        }
        pos += literal.length
    }

    private fun readHex4(): Int {
        if (pos + 4 > input.size) fail("Truncated \\uXXXX escape")
        var code = 0
        repeat(4) {
            val digit = hexValue(input[pos++].toInt() and 0xFF)
            if (digit < 0) fail("Invalid hex digit in \\uXXXX escape at byte ${pos - 1}")
            code = (code shl 4) or digit
        }
        return code
    }

    private fun skipWhitespace() {
        while (pos < input.size) {
            when (input[pos].toInt() and 0xFF) {
                ' '.code, '\t'.code, '\n'.code, '\r'.code -> pos++
                else -> return
            }
        }
    }

    private fun peek(): Int {
        if (pos >= input.size) fail("Unexpected end of JSON input")
        return input[pos].toInt() and 0xFF
    }

    private fun next(): Int {
        if (pos >= input.size) fail("Unexpected end of JSON input")
        return input[pos++].toInt() and 0xFF
    }

    private fun expect(expected: Char) {
        if (next() != expected.code) fail("Expected '$expected' at byte ${pos - 1}")
    }

    private fun fail(message: String): Nothing = throw IllegalArgumentException(message)
}

private fun keyEquals(buffer: StringBuilder, expected: String): Boolean {
    if (buffer.length != expected.length) return false
    for (i in expected.indices) {
        if (buffer[i] != expected[i]) return false
    }
    return true
}

private fun parseByteToken(piece: CharSequence): Int {
    if (piece.length != 6 ||
        piece[0] != '<' || piece[1] != '0' || piece[2] != 'x' || piece[5] != '>'
    ) return -1
    val hi = hexValue(piece[3].code)
    val lo = hexValue(piece[4].code)
    if (hi < 0 || lo < 0) return -1
    return (hi shl 4) or lo
}

private fun hexValue(code: Int): Int = when (code) {
    in '0'.code..'9'.code -> code - '0'.code
    in 'A'.code..'F'.code -> code - 'A'.code + 10
    in 'a'.code..'f'.code -> code - 'a'.code + 10
    else -> -1
}

private fun isDigit(code: Int): Boolean = code in '0'.code..'9'.code

// CNRD v1 has the tokenizer immediately after the 906 tensor descriptors.
// These offsets apply only to the file verified against MODEL_HASH.
private fun vocabulary(file: File): ReduxVocabulary {
    val json = ByteArray(1_816_684)
    RandomAccessFile(file, "r").use {
        it.seek(108_992)
        it.readFully(json)
    }
    return ReduxVocabulary(json)
}

internal class ReduxModel(
    context: Context,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    computeDispatcher: CoroutineDispatcher = ioDispatcher,
) : SingleFileModel(
    context, scope, ioDispatcher, computeDispatcher, "cohere-nano-redux", "Cohere Nano Redux", "cohere-nano-redux.bin",
    MODEL_BYTES, MODEL_HASH, MODEL_URL,
) {
    private val lock = Mutex()
    private val tokenizer by lazy { vocabulary(weights) }
    private var nativeHandle = 0L

    override suspend fun validate(staged: File) {
        vocabulary(staged)
    }

    override suspend fun activate(weights: File) {
        lock.withLock {
            closeHandleLocked()
        }
    }

    override suspend fun preloadWeights() {
        lock.withLock {
            if (!visible) return
            tokenizer
            openHandleLocked()
        }
    }

    override fun setVisible(visible: Boolean) {
        super.setVisible(visible)
        if (visible) return
        scope.launch(ioDispatcher + NonCancellable) {
            lock.withLock {
                if (!this@ReduxModel.visible) closeHandleLocked()
            }
        }
    }

    suspend fun close() {
        lock.withLock {
            closeHandleLocked()
        }
    }

    private fun openHandleLocked() {
        if (nativeHandle == 0L) {
            nativeHandle = ReduxNative.open(weights.absolutePath)
            check(nativeHandle != 0L) { "Could not load Cohere Nano Redux." }
        }
    }

    private fun closeHandleLocked() {
        if (nativeHandle != 0L) {
            ReduxNative.close(nativeHandle)
            nativeHandle = 0L
        }
    }

    override suspend fun transcribe16k(samples: FloatArray): String = lock.withLock {
        if (!visible) throw CancellationException("Dictation is no longer visible.")
        openHandleLocked()
        currentCoroutineContext().ensureActive()
        tokenizer.decode(ReduxNative.transcribe(nativeHandle, samples))
    }
}
