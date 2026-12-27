package dev.tether.core.rpc

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

class FramingException(message: String) : IOException(message)

/** NDJSON 줄 읽기. 한 줄이 [maxBytes] 를 넘으면 더 읽지 않고 실패시켜 메모리를 지킨다. */
class LineReader(private val input: InputStream, private val maxBytes: Int) {
    private val buf = ByteArray(64 * 1024)
    private var pos = 0
    private var end = 0

    /** 다음 줄(줄바꿈 제외). 스트림이 끝나면 null. 줄바꿈 없이 끝난 조각은 잘린 것이므로 버린다. */
    fun readLine(): String? {
        var acc: ByteArrayOutputStream? = null
        while (true) {
            if (pos == end) {
                val n = input.read(buf)
                if (n < 0) return null
                pos = 0; end = n
                if (n == 0) continue
            }
            var i = pos
            while (i < end && buf[i] != '\n'.code.toByte()) i++
            val total = (acc?.size() ?: 0) + (i - pos)
            if (total > maxBytes) throw FramingException("서버가 허용 크기(${maxBytes / 1024 / 1024} MiB)를 넘는 줄을 보냈습니다.")
            if (i < end) {
                val line = if (acc == null) decode(buf, pos, i - pos) else {
                    acc.write(buf, pos, i - pos)
                    val all = acc.toByteArray(); decode(all, 0, all.size)
                }
                pos = i + 1
                return line.removeSuffix("\r")
            }
            if (acc == null) acc = ByteArrayOutputStream(maxOf(8192, (i - pos) * 2))
            acc.write(buf, pos, i - pos)
            pos = end
        }
    }

    private fun decode(b: ByteArray, off: Int, len: Int): String = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(b, off, len)).toString()
    } catch (e: CharacterCodingException) { throw FramingException("서버가 UTF-8 이 아닌 데이터를 보냈습니다.") }
}
