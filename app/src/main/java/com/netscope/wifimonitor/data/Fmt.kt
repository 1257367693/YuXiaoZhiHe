package com.netscope.wifimonitor.data

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Fmt {

    /** 速率：字节/秒 -> 人类可读 */
    fun rate(bytesPerSec: Long): String {
        val v = bytesPerSec.coerceAtLeast(0)
        return when {
            v < 1024 -> "$v B/s"
            v < 1024L * 1024 -> String.format(Locale.US, "%.1f KB/s", v / 1024.0)
            v < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.2f MB/s", v / 1048576.0)
            else -> String.format(Locale.US, "%.2f GB/s", v / 1073741824.0)
        }
    }

    /** 字节总量 */
    fun bytes(v: Long): String {
        val b = v.coerceAtLeast(0)
        return when {
            b < 1024 -> "$b B"
            b < 1024L * 1024 -> String.format(Locale.US, "%.1f KB", b / 1024.0)
            b < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", b / 1048576.0)
            else -> String.format(Locale.US, "%.2f GB", b / 1073741824.0)
        }
    }

    fun duration(sec: Long): String {
        val s = sec.coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val ss = s % 60
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, ss)
        } else {
            String.format(Locale.US, "%02d:%02d", m, ss)
        }
    }

    /** 时间戳 -> MM-dd HH:mm */
    fun dateTime(epochMs: Long): String {
        if (epochMs <= 0) return "-"
        return runCatching {
            SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(epochMs))
        }.getOrDefault("-")
    }

    fun rssiLabel(rssi: Int): String = when {
        rssi >= -50 -> "极佳"
        rssi >= -60 -> "良好"
        rssi >= -70 -> "一般"
        rssi >= -80 -> "较弱"
        else -> "很差"
    }

    /** 带宽读数，单位 Mbps；保留合适精度，避免大数值把行宽撑开 */
    fun mbps(value: Double): String {
        val v = if (value.isFinite() && value > 0) value else 0.0
        return when {
            v >= 100 -> String.format(Locale.US, "%.0f", v)
            v >= 10 -> String.format(Locale.US, "%.1f", v)
            else -> String.format(Locale.US, "%.2f", v)
        }
    }

    /** 毫秒读数 */
    fun ms(value: Double): String {
        if (!value.isFinite() || value <= 0) return "-"
        return if (value >= 100) String.format(Locale.US, "%.0f ms", value)
        else String.format(Locale.US, "%.1f ms", value)
    }
}
