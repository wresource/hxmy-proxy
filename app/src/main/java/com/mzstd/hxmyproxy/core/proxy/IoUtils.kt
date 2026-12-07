package com.mzstd.hxmyproxy.core.proxy

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.InputStream
import java.io.IOException

internal object HttpWireLimits {
    const val LINE_BYTES = 64 * 1024
    const val HEADER_TEXT_BYTES = 256 * 1024
    const val HEADER_COUNT = 256
}
internal class HttpMetadataLimitException : IOException("HTTP metadata limit exceeded")

/** The parser owns this stream until a successful upgrade hands the socket to a relay.
 * Transfer only bytes already read past the headers, without waiting for any more I/O. */
internal class HttpRequestInput(input: InputStream) : BufferedInputStream(input, 4096) {
    fun takeBufferedBytes(): ByteArray {
        if (pos == count) return EMPTY
        return buf.copyOfRange(pos, count).also { pos = count }
    }

    private companion object { val EMPTY = ByteArray(0) }
}
internal class HttpHeaderBudget {
    private var bytes = 0
    private var count = 0
    fun observe(line: String) {
        bytes += line.length + 2
        if (++count > HttpWireLimits.HEADER_COUNT || bytes > HttpWireLimits.HEADER_TEXT_BYTES) throw HttpMetadataLimitException()
    }
}

/** 安静关闭，吞掉异常（用于 finally / 清理路径）。 */
internal fun Closeable.closeQuietly() = try { close() } catch (_: Throwable) {}

/** 读满 [buf]；若流提前结束抛 [EOFException]。 */
internal fun readFully(input: InputStream, buf: ByteArray) {
    var off = 0
    while (off < buf.size) {
        val n = input.read(buf, off, buf.size - off)
        if (n < 0) throw EOFException()
        off += n
    }
}

/**
 * 从调用方持有的流读一行（以 \n 结束，去掉结尾 \r）。
 * 同一流继续读取正文。切换到原始 channel 时调用方须移交已预读的数据。
 * 返回 null 表示流已结束且无内容。
 */
internal fun readAsciiLine(input: InputStream): String? {
    val sb = StringBuilder()
    var bytes = 0
    while (true) {
        val c = input.read()
        if (c < 0) return if (sb.isEmpty()) null else sb.toString()
        if (c == '\n'.code) break
        // Count discarded CR bytes too, so an endless CR stream is also bounded.
        if (++bytes > HttpWireLimits.LINE_BYTES) throw HttpMetadataLimitException()
        if (c != '\r'.code) sb.append(c.toChar())
    }
    return sb.toString()
}
