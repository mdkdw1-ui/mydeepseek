package com.dsa.nativeapp

/**
 * DeepSeek 응답에서 파일 블록과 명령 블록을 추출합니다.
 *
 * 파일 블록 형식:
 * ===FILE: app/src/main/java/com/example/MainActivity.kt===
 * 파일 전체 내용
 * ===END===
 *
 * 명령 블록 형식:
 * ===CMD===
 * 실행할 셸 명령
 * ===END===
 */
object FileBlockParser {

    data class FileBlock(val path: String, val content: String)
    data class CmdBlock(val command: String)

    private val FILE_REGEX = Regex(
        "===FILE:\\s*(.+?)===\\s*\\n(.*?)\\n===END===",
        RegexOption.DOT_MATCHES_ALL
    )

    private val CMD_REGEX = Regex(
        "===CMD===\\s*\\n(.*?)\\n===END===",
        RegexOption.DOT_MATCHES_ALL
    )

    fun parseFiles(text: String): List<FileBlock> {
        val result = mutableListOf<FileBlock>()
        for (match in FILE_REGEX.findAll(text)) {
            val rawPath = match.groupValues[1].trim().trim('`', '"', '\'')
            val path = normalizePath(rawPath) ?: continue
            var content = match.groupValues[2]
            content = stripCodeFence(content)
            if (!content.endsWith("\n")) content += "\n"
            result.add(FileBlock(path, content))
        }
        // 같은 경로가 여러 번 나오면 마지막 것만 사용
        val byPath = LinkedHashMap<String, FileBlock>()
        for (block in result) byPath[block.path] = block
        return byPath.values.toList()
    }

    fun parseCmds(text: String): List<CmdBlock> {
        val result = mutableListOf<CmdBlock>()
        for (match in CMD_REGEX.findAll(text)) {
            val command = stripCodeFence(match.groupValues[1]).trim()
            if (command.isNotBlank()) result.add(CmdBlock(command))
        }
        return result
    }

    /** 저장소 밖으로 나가는 경로는 거부합니다. */
    private fun normalizePath(raw: String): String? {
        var path = raw.replace('\\', '/').trim()
        while (path.startsWith("./")) path = path.removePrefix("./")
        if (path.isBlank()) return null
        if (path.startsWith("/")) return null
        if (path.split("/").any { it == ".." || it.isBlank() }) return null
        return path
    }

    /** DeepSeek가 코드펜스로 감싼 경우 펜스 줄만 제거합니다. */
    private fun stripCodeFence(content: String): String {
        val lines = content.lines().toMutableList()
        if (lines.isNotEmpty() && lines.first().trimStart().startsWith("```")) {
            lines.removeAt(0)
        }
        if (lines.isNotEmpty() && lines.last().trim() == "```") {
            lines.removeAt(lines.lastIndex)
        }
        return lines.joinToString("\n")
    }
}
