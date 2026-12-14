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

    // 공백 변형(=== FILE : 경로 ===, === END ===)까지 허용합니다.
    private val FILE_START_REGEX = Regex("""===\s*FILE\s*:\s*(.+?)\s*===""")
    private val END_REGEX = Regex("""===\s*END\s*===""")
    private val DONE_LINE_REGEX = Regex("""(?m)^\s*DONE\s*$""")

    private val CMD_REGEX = Regex(
        """===\s*CMD\s*===\s*\n(.*?)\n\s*===\s*END\s*===""",
        RegexOption.DOT_MATCHES_ALL
    )

    private val FENCE_REGEX = Regex(
        "```[^\n]*\n(.*?)\n```",
        RegexOption.DOT_MATCHES_ALL
    )

    private val PATH_REGEX = Regex(
        """([A-Za-z0-9_./-]+\.(?:kt|kts|xml|gradle|properties|json|ya?ml|md|txt|gitignore))"""
    )

    fun parseFiles(text: String): List<FileBlock> {
        val result = mutableListOf<FileBlock>()
        // END 표시가 빠져도 다음 FILE 표시까지를 내용으로 봅니다.
        val starts = FILE_START_REGEX.findAll(text).toList()
        for ((index, match) in starts.withIndex()) {
            val rawPath = match.groupValues[1].trim().trim('`', '"', '\'')
            val pathCandidate = PATH_REGEX.find(rawPath)?.value ?: rawPath
            val path = normalizePath(pathCandidate) ?: continue
            val contentStart = match.range.last + 1
            val contentEnd = if (index + 1 < starts.size) {
                starts[index + 1].range.first
            } else {
                text.length
            }
            var content = text.substring(contentStart, contentEnd)
            END_REGEX.find(content)?.let { end ->
                content = content.substring(0, end.range.first)
            }
            content = DONE_LINE_REGEX.replace(content, "")
            content = stripCodeFence(content.trim('\n', '\r'))
            if (content.isBlank()) continue
            if (!content.endsWith("\n")) content += "\n"
            result.add(FileBlock(path, content))
        }
        if (result.isEmpty()) {
            result.addAll(parseFencedFiles(text))
        }
        // 같은 경로가 여러 번 나오면 마지막 것만 사용
        val byPath = LinkedHashMap<String, FileBlock>()
        for (block in result) byPath[block.path] = block
        return byPath.values.toList()
    }

    /**
     * 형식을 지키지 않고 코드펜스로 출력한 경우의 폴백.
     * 펜스 바로 앞부분에서 파일 경로를 찾아 연결합니다.
     */
    private fun parseFencedFiles(text: String): List<FileBlock> {
        val result = mutableListOf<FileBlock>()
        for (match in FENCE_REGEX.findAll(text)) {
            val content = match.groupValues[1]
            if (content.isBlank()) continue
            val before = text.substring(
                maxOf(0, match.range.first - 400),
                match.range.first
            )
            val pathMatch = PATH_REGEX.findAll(before).lastOrNull() ?: continue
            val path = normalizePath(pathMatch.groupValues[1]) ?: continue
            // 경로가 펜스에서 너무 멀면 다른 파일 설명일 수 있어 제외
            if (before.length - pathMatch.range.last > 200) continue
            var body = content
            if (!body.endsWith("\n")) body += "\n"
            result.add(FileBlock(path, body))
        }
        return result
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
        // 프롬프트 예시 문구(저장소 기준 상대 경로 등)가 파일로 올라가지 않게 막습니다.
        if (path.contains(" ")) return null
        if (!path.contains(".") && !path.contains("/")) return null
        if (path.any { it in '가'..'힣' }) return null
        // build.gradle.kt 같은 오타 경로는 올바른 이름으로 고쳐 올립니다.
        if (path.endsWith(".gradle.kt")) {
            path = path.removeSuffix(".kt") + ".kts"
        }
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
