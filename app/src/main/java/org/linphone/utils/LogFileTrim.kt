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
 * newest [maxBytes], starting at a line boundary. The SDK appends to a file only while it is under the
 * limit (it rotates on the next write after it passes it), so the file cut here is never the open one.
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

    /** Rewrites [f] to its last [maxBytes] bytes, from the first line start in that tail. */
    fun keepTail(f: File, maxBytes: Long): Long {
        val size = f.length()
        if (size <= maxBytes) return 0
        val tmp = File(f.parentFile, f.name + ".trim")
        RandomAccessFile(f, "r").use { src ->
            var start = size - maxBytes
            src.seek(start)
            // skip the partial first line
            while (start < size) {
                val b = src.read()
                start++
                if (b == -1 || b == '\n'.code) break
            }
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
}
