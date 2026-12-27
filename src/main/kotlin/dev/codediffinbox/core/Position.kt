package dev.codediffinbox.core

import com.intellij.util.xmlb.annotations.Property
import java.security.MessageDigest
import kotlin.math.abs

/** 行号从零开始，统一视图先映射到原文件。folds 保存有符号的行号加一，正数代表展开。 */
data class Position(
    @field:Property val right: Boolean = true,
    @field:Property val line: Int = 0,
    @field:Property val pixel: Int = 0,
    @field:Property val horizontal: Int = 0,
    @field:Property val context: String = "",
    @field:Property val folds: List<Int> = emptyList(),
)

/** 与 IDEA Document 使用同样的换行约定。仅当前文件构造行索引，全文重定位放在后台。 */
class Lines(val text: String) {
    private val starts = IntArray(text.count { it == '\n' } + 1).also { offsets ->
        var n = 1
        for (i in text.indices) if (text[i] == '\n') offsets[n++] = i + 1
    }

    private fun fingerprint(line: Int, digest: MessageDigest): String {
        if (line !in starts.indices) return "-"
        val start = starts[line]
        val end = starts.getOrNull(line + 1)?.minus(1) ?: text.length
        val sample = text.substring(start, minOf(end, start + 512))
        val bytes = digest.digest(sample.toByteArray())
        return java.util.HexFormat.of().formatHex(bytes, 0, 12)
    }

    fun context(line: Int): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return (-2..2).joinToString(".") { fingerprint(line + it, digest) }
    }

    /** 同段重复出现时，优先匹配上下文最完整、与原行最近的位置。 */
    fun locate(mark: Position, checkCancelled: () -> Unit = {}): Int? {
        val expected = mark.context.split('.')
        if (expected.size != 5) return null
        if (mark.line in starts.indices && context(mark.line) == mark.context) return mark.line
        val digest = MessageDigest.getInstance("SHA-256")
        var best: Int? = null
        var score = 0
        val window = Array(5) { "-" }
        for (i in 0..starts.size + 1) {
            if (i % 1024 == 0) checkCancelled()
            window[i % 5] = fingerprint(i, digest)
            val line = i - 2
            if (line < 0) continue
            var matches = 0
            for (j in 0..4) {
                if (expected[j] != "-" && expected[j] == window[(i + 1 + j) % 5]) {
                    matches += if (j == 2) 3 else 1
                }
            }
            if (matches < 3 || matches == 3 && window[(i + 3) % 5] == expected[2] &&
                expected.count { it != "-" } > 1
            ) continue
            if (matches > score || matches == score && abs(line - mark.line) < abs((best ?: 0) - mark.line)) {
                best = line
                score = matches
            }
        }
        return best
    }
}

data class Comparison(val before: Lines, val after: Lines) {
    fun lines(right: Boolean) = if (right) after else before
}
