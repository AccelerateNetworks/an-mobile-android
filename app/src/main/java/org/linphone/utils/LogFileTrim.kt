/*
 * Copyright (c) 2026 Accelerate Networks.
 *
 * This file is part of linphone-android
 * (see https://www.linphone.org).
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package org.linphone.utils

import java.io.File
import java.io.RandomAccessFile

/**
 * Keeps the closed log collection file within the size the upload expects.
 *
 * The SDK's log file size limit is process-wide and can only be set through a Core, so log lines written
 * before the Core starts use the SDK default (10 MB). The file that grew under that default stays oversized
 * after the limit drops to [AutoLogUploadPolicy.MAX_LOG_FILE_BYTES], and an upload sent ~14 MB instead of
 * at most two 5 MB files. Before an upload, any log file larger than the limit plus a margin is cut to its
 * newest [maxBytes], starting at the first log record in that tail (a line that begins with the SDK's
 * "YYYY-MM-DD HH:MM:SS:mmm " timestamp). A SIP message is one record over several lines, and the log
 * intake refuses an upload whose first line has no timestamp. The SDK appends to a file only while it is
 * under the limit (it rotates on the next write after it passes it), so the file cut here is never the
 * open one.
 */
object LogFileTrim {
    // The open file can pass the limit by one log line before the SDK rotates it
    const val MARGIN_BYTES = 256L * 1024

    /** Returns the bytes removed in total. */
    fun trimOversized(dir: File, prefix: String, maxBytes: Long): Long {
        var removed = 0L
        for (idx in 1..2) {
            val f = File(dir, "$prefix$idx.log")
            if (f.length() > maxBytes + MARGIN_BYTES) removed += keepTail(f, maxBytes)
        }
        return removed
    }

    /** Rewrites [f] to its last [maxBytes] bytes, from the first log record start in that tail. */
    fun keepTail(f: File, maxBytes: Long): Long {
        val size = f.length()
        if (size <= maxBytes) return 0
        val tmp = File(f.parentFile, f.name + ".trim")
        RandomAccessFile(f, "r").use { src ->
            val tailStart = size - maxBytes
            val start = firstRecordStart(src, tailStart, size) ?: firstLineStart(src, tailStart, size)
            src.seek(start)
            tmp.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = src.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            }
        }
        if (!tmp.renameTo(f)) {
            tmp.delete()
            return 0
        }
        return size - f.length()
    }

    /** Offset just after the first newline at or after [from] (the partial first line is skipped). */
    private fun firstLineStart(src: RandomAccessFile, from: Long, size: Long): Long {
        var pos = from
        src.seek(pos)
        while (pos < size) {
            val b = src.read()
            pos++
            if (b == -1 || b == '\n'.code) break
        }
        return pos
    }

    /** Offset of the first line after [from] that starts a log record, or null if the tail has none. */
    private fun firstRecordStart(src: RandomAccessFile, from: Long, size: Long): Long? {
        var pos = firstLineStart(src, from, size)
        val head = ByteArray(RECORD_HEAD_LENGTH)
        while (pos < size) {
            src.seek(pos)
            val n = src.read(head)
            if (n == RECORD_HEAD_LENGTH && isRecordHead(head)) return pos
            pos = firstLineStart(src, pos, size)
        }
        return null
    }

    // "2026-12-31 09:33:54:131 " (the SDK log line prefix the upload intake checks)
    private const val RECORD_HEAD_LENGTH = 24

    internal fun isRecordHead(b: ByteArray): Boolean {
        if (b.size < RECORD_HEAD_LENGTH) return false
        val digits = intArrayOf(0, 1, 2, 3, 5, 6, 8, 9, 11, 12, 14, 15, 17, 18, 20, 21, 22)
        for (i in digits) if (b[i] < '0'.code.toByte() || b[i] > '9'.code.toByte()) return false
        return b[4] == '-'.code.toByte() && b[7] == '-'.code.toByte() && b[10] == ' '.code.toByte() &&
            b[13] == ':'.code.toByte() && b[16] == ':'.code.toByte() && b[19] == ':'.code.toByte() &&
            b[23] == ' '.code.toByte()
    }
}
