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
    // 헤더와 END는 줄 맨 앞(들여쓰기 허용)에 단독으로 있을 때만
    // 마커로 봅니다. 예전에는 본문 어디에 있든 마커로 봐서,
    // 코드 속 "== END ==" 비교나 문자열 속 ===FILE: ...===,
    // 프롬프트 템플릿 줄 때문에 파일이 중간에서 잘렸습니다.
    private val FILE_START_REGEX =
        Regex("""(?m)^[ \t]*===\s*FILE\s*:\s*(.+?)\s*===""")
    private val END_REGEX =
        Regex("""(?m)^[ \t]*={1,3}[ \t]*END[ \t]*={1,3}[ \t]*$""")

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

    // 큰 파일 부분 수정 형식:
    // ===PATCH: 경로===
    // ---찾기---
    // 기존 코드 (제공된 소스에서 그대로 복사)
    // ---바꾸기---
    // 새 코드
    // ===END===
    private val PATCH_START_REGEX =
        Regex("""(?m)^[ \t]*={1,3}\s*PATCH\s*:\s*(.+?)\s*={1,3}""")
    const val PATCH_MARKER = "\u0000PATCH\u0000"

    fun parseFiles(text: String): List<FileBlock> {
        val result = mutableListOf<FileBlock>()
        val patchStarts = PATCH_START_REGEX.findAll(text).toList()
        val fileStarts = FILE_START_REGEX.findAll(text).toList()
        // END가 빠진 블록이 다음 블록(종류 무관) 헤더까지 삼키지 않게,
        // 유효한 경로를 가진 가장 가까운 다음 헤더에서 본문을 자릅니다.
        // 프롬프트 템플릿 헤더(한글·공백 경로)는 경계로 치지 않습니다.
        fun isValidHeader(m: MatchResult): Boolean {
            val raw = m.groupValues[1].trim().trim('`', '"', '\'')
            val cand = PATH_REGEX.find(raw)?.value ?: raw
            return normalizePath(cand) != null
        }
        val headerStarts = (patchStarts + fileStarts)
            .filter { isValidHeader(it) }
            .map { it.range.first }
            .sorted()
        fun bodyEnd(from: Int): Int =
            headerStarts.firstOrNull { it > from } ?: text.length
        for ((index, match) in patchStarts.withIndex()) {
            val rawPath = match.groupValues[1].trim().trim('`', '"', '\'')
            val pathCandidate = PATH_REGEX.find(rawPath)?.value ?: rawPath
            val path = normalizePath(pathCandidate) ?: continue
            val contentStart = match.range.last + 1
            val body = text.substring(contentStart, bodyEnd(match.range.first))
            // 한 PATCH 블록 안에 찾기/바꾸기 쌍이 여러 개일 수 있고,
            // 쌍마다 ===END===가 붙을 수도 있습니다. 그래서 본문 전체를
            // 첫 END에서 자르지 않고, 쌍마다 바꾸기 부분만 END에서 자릅니다.
            val segments = body.split("---찾기---").drop(1)
            for (segment in segments) {
                val replaceMark = segment.indexOf("---바꾸기---")
                if (replaceMark < 0) continue
                val find = stripCodeFence(
                    segment.substring(0, replaceMark).trim('\n', '\r')
                )
                var replaceRaw =
                    segment.substring(replaceMark + "---바꾸기---".length)
                // 바꾸기 본문에 프롬프트 템플릿의 ===END=== 줄이
                // 들어갈 수 있어, 첫 END가 아니라 마지막 END에서
                // 자릅니다. 진짜 종료 마커는 본문 뒤 마지막에 옵니다.
                END_REGEX.findAll(replaceRaw).lastOrNull()?.let { end ->
                    replaceRaw = replaceRaw.substring(0, end.range.first)
                }
                // END 없이 DONE으로 끝난 경우만 마지막 줄을 걷어냅니다.
                val replace = stripCodeFence(
                    replaceRaw.trim('\n', '\r')
                        .replace(Regex("""\n\s*DONE\s*$"""), "")
                )
                if (find.isBlank()) continue
                result.add(
                    FileBlock(path, PATCH_MARKER + find + "\u0000" + replace)
                )
            }
        }
        // END 표시가 빠져도 다음 FILE 표시까지를 내용으로 봅니다.
        for ((index, match) in fileStarts.withIndex()) {
            val rawPath = match.groupValues[1].trim().trim('`', '"', '\'')
            val pathCandidate = PATH_REGEX.find(rawPath)?.value ?: rawPath
            val path = normalizePath(pathCandidate) ?: continue
            val contentStart = match.range.last + 1
            var content = text.substring(contentStart, bodyEnd(match.range.first))
            val endMark = END_REGEX.findAll(content).lastOrNull()
            if (endMark != null) {
                content = content.substring(0, endMark.range.first)
            } else {
                // END 없이 DONE으로 끝난 경우만 마지막 DONE 줄을
                // 걷어냅니다. 본문 중간에 단독으로 있는 DONE
                // (enum 항목 등)은 파일 내용이므로 지우지 않습니다.
                val lines = content.trimEnd('\n', '\r').lines().toMutableList()
                while (lines.isNotEmpty() && lines.last().isBlank()) {
                    lines.removeAt(lines.lastIndex)
                }
                if (lines.isNotEmpty() && lines.last().trim() == "DONE") {
                    lines.removeAt(lines.lastIndex)
                }
                content = lines.joinToString("\n")
            }
            content = stripCodeFence(content.trim('\n', '\r'))
            if (content.isBlank()) continue
            if (!content.endsWith("\n")) content += "\n"
            result.add(FileBlock(path, content))
        }
        if (result.isEmpty()) {
            result.addAll(parseFencedFiles(text))
        }
        // 같은 경로가 여러 번 나오면 마지막 것만 사용하되,
        // PATCH는 여러 개를 이어 붙여 모두 적용합니다.
        val byPath = LinkedHashMap<String, FileBlock>()
        for (block in result) {
            val prev = byPath[block.path]
            if (prev != null &&
                prev.content.startsWith(PATCH_MARKER) &&
                block.content.startsWith(PATCH_MARKER)
            ) {
                byPath[block.path] = FileBlock(
                    block.path, prev.content + "\u0001" + block.content
                )
            } else {
                byPath[block.path] = block
            }
        }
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
