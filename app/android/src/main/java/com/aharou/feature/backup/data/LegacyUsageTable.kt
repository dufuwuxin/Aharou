package com.aharou.feature.backup.data

private const val REPORT_ROWS = 7
private const val ROW_SEPARATORS = 4
private const val TOTAL_COLUMN = 3

internal fun isLegacyUsageTable(content: String): Boolean {
    val lines = content.split('\n')
    if (lines.size != REPORT_ROWS || lines[0] != "| 项目 | 今日 | 累计 |" || lines[1] != "|---|---|---|") {
        return false
    }
    val labels = listOf("调用次数", "输入 tokens", "输出 tokens", "缓存命中 tokens", "预估费用")
    return labels.indices.all { index ->
        val line = lines[index + 2]
        line.startsWith("| ${labels[index]} | ") && line.endsWith(" |") &&
            line.count { it == '|' } == ROW_SEPARATORS && line.split('|').let { columns ->
                columns[2].startsWith(" ") && columns[2].endsWith(" ") &&
                    columns[TOTAL_COLUMN].startsWith(" ") && columns[TOTAL_COLUMN].endsWith(" ")
            }
    }
}
