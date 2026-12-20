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
    // FILE도 PATCH처럼 등호 1~3개를 허용합니다. 예전에는 FILE만
    // 등호 3개를 요구해서 ==FILE: 경로== 로 온 응답을 통째로 놓쳤습니다.
    private val FILE_START_REGEX =
        Regex("""(?m)^[ \t]*={1,3}\s*FILE\s*:\s*(.+?)\s*={1,3}""")
    private val END_REGEX =
        Regex("""(?m)^[ \t]*={1,3}[ \t]*END[ \t]*={1,3}[ \t]*$""")

    private val CMD_REGEX = Regex(
        """(?m)^[ \t]*={1,3}\s*CMD\s*={1,3}[ \t]*\n(.*?)\n[ \t]*={1,3}\s*END\s*={1,3}[ \t]*$""",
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

    private fun isValidHeader(m: MatchResult): Boolean {
        val raw = m.groupValues[1].trim().trim('`', '"', '\'')
        val cand = PATH_REGEX.find(raw)?.value ?: raw
        return normalizePath(cand) != null
    }

    /**
     * FILE/PATCH 블록 본문이 차지하는 구간. 이 구간 안의 CMD 블록이나
     * 코드펜스는 파일 내용이지 별도 명령/파일이 아닙니다. 예전에는
     * 파일 내용 속 CMD 예시를 실제 명령으로 뽑아 실행 확인 창에 올렸습니다.
     */
    private fun protectedRanges(text: String): List<IntRange> {
        val headers = (PATCH_START_REGEX.findAll(text) +
            FILE_START_REGEX.findAll(text))
            .filter { isValidHeader(it) }
            .sortedBy { it.range.first }
            .toList()
        return headers.mapIndexed { index, header ->
            val segmentEnd = headers.getOrNull(index + 1)?.range?.first
                ?: text.length
            val segment = text.substring(header.range.first, segmentEnd)
            val endMark = END_REGEX.findAll(segment).lastOrNull()
            val rangeEnd = if (endMark != null) {
                header.range.first + endMark.range.last + 1
            } else {
                segmentEnd
            }
            header.range.first until rangeEnd
        }
    }

    /**
     * 같은 파일 PATCH를 이어 붙입니다. 찾기 부분이 같은 PATCH가 다시 오면
     * (교정 턴에서 같은 수정을 고쳐 보낸 경우) 둘 다 적용하려다 두 번째
     * 찾기가 실패해 push 전체가 중단되므로, 같은 찾기끼리는 마지막 것만
     * 남깁니다.
     */
    fun mergePatchContent(prev: String, next: String): String {
        fun findKey(segment: String): String {
            val body = segment.removePrefix(PATCH_MARKER)
            val sep = body.indexOf("\u0000")
            return if (sep < 0) body else body.substring(0, sep)
        }
        val segments = prev.split("\u0001").toMutableList()
        for (segment in next.split("\u0001")) {
            val key = findKey(segment)
            val existing = segments.indexOfFirst { findKey(it) == key }
            if (existing >= 0) segments[existing] = segment
            else segments.add(segment)
        }
        return segments.joinToString("\u0001")
    }

    /**
     * 이미 받은 전체 파일 내용에 PATCH를 적용합니다. 턴을 나눠 FILE을
     * 받은 뒤 같은 파일 PATCH가 오면 예전에는 PATCH가 FILE을 덮어써
     * 전체 내용이 사라졌습니다. 찾기 부분이 전체 내용에 없으면 그
     * PATCH는 건너뜁니다(원격 기준 PATCH였다면 전체 파일이 우선합니다).
     */
    fun applyPatchExact(content: String, patchContent: String): String {
        var result = content
        for (part in patchContent.split("\u0001")) {
            val body = part.removePrefix(PATCH_MARKER)
            val sep = body.indexOf("\u0000")
            if (sep < 0) continue
            val find = body.substring(0, sep)
            val replace = body.substring(sep + 1)
            if (find.isNotEmpty() && result.contains(find)) {
                result = result.replaceFirst(find, replace)
            }
        }
        return result
    }

    enum class PatchMatchType { EXACT, TRAILING_WHITESPACE, TRIMMED_INDENT }

    data class PatchApplyResult(
        val content: String,
        val matchType: PatchMatchType?
    ) {
        val applied: Boolean get() = matchType != null
    }

    private data class LineSpan(
        val start: Int,
        val contentEnd: Int,
        val end: Int
    )

    /**
     * PATCH 찾기 구간을 3단계로 매칭합니다.
     * 1. 원본과 바이트 100% 일치(기존 동작 그대로 즉시 치환)
     * 2. 줄 끝 공백만 다른 경우(줄 단위, 전체 파일에서 유일하게 1곳일 때만)
     * 3. 각 줄 앞뒤 공백(들여쓰기)만 다른 경우(전체 파일에서 유일하게 1곳일 때만)
     * 2·3단계는 0곳이거나 2곳 이상이면 적용하지 않아 오치환을 막습니다.
     */
    fun applyPatchSmart(
        content: String,
        find: String,
        replace: String
    ): PatchApplyResult {
        if (find.isEmpty()) return PatchApplyResult(content, null)
        val exactIndex = content.indexOf(find)
        if (exactIndex >= 0) {
            return PatchApplyResult(
                content.substring(0, exactIndex) + replace +
                    content.substring(exactIndex + find.length),
                PatchMatchType.EXACT
            )
        }
        val normalizedFind = find.trim('\n', '\r')
        if (normalizedFind.isBlank()) return PatchApplyResult(content, null)
        val trailingRange = matchIgnoringTrailingWhitespace(content, normalizedFind)
        if (trailingRange != null) {
            return PatchApplyResult(
                content.substring(0, trailingRange.first) + replace +
                    content.substring(trailingRange.last + 1),
                PatchMatchType.TRAILING_WHITESPACE
            )
        }
        val trimmedRange = matchIgnoringLineIndent(content, normalizedFind)
        if (trimmedRange != null) {
            val indent = lineIndentAt(content, trimmedRange.first)
            val aligned = alignReplacement(replace, indent)
            return PatchApplyResult(
                content.substring(0, trimmedRange.first) + aligned +
                    content.substring(trimmedRange.last + 1),
                PatchMatchType.TRIMMED_INDENT
            )
        }
        return PatchApplyResult(content, null)
    }

    /** 기존 호출부 호환용: 여러 PATCH 조각을 3단계 매칭으로 적용합니다. */
    fun applyPatchAuto(content: String, patchContent: String): String {
        var result = content
        for (part in patchContent.split("\u0001")) {
            val body = part.removePrefix(PATCH_MARKER)
            val sep = body.indexOf("\u0000")
            if (sep < 0) continue
            val find = body.substring(0, sep)
            val replace = body.substring(sep + 1)
            val outcome = applyPatchSmart(result, find, replace)
            if (outcome.applied) result = outcome.content
        }
        return result
    }

    private fun splitLineSpans(text: String): List<LineSpan> {
        if (text.isEmpty()) return emptyList()
        val spans = mutableListOf<LineSpan>()
        var i = 0
        val length = text.length
        while (i < length) {
            val start = i
            var contentEnd = length
            var end = length
            var j = i
            while (j < length) {
                if (text[j] == '\n') {
                    contentEnd = if (j > start && text[j - 1] == '\r') j - 1 else j
                    end = j + 1
                    break
                }
                j++
            }
            spans.add(LineSpan(start, contentEnd, end))
            i = end
        }
        return spans
    }

    private fun lineText(text: String, span: LineSpan): String =
        text.substring(span.start, span.contentEnd)

    private fun matchIgnoringTrailingWhitespace(
        content: String,
        find: String
    ): IntRange? {
        val spans = splitLineSpans(content)
        val findLines = find.split('\n').map { it.trimEnd(' ', '\t', '\r') }
        if (findLines.isEmpty() || findLines.size > spans.size) return null
        var matchStart = -1
        var matchEnd = -1
        var count = 0
        for (i in 0..spans.size - findLines.size) {
            var matched = true
            for (j in findLines.indices) {
                val line = lineText(content, spans[i + j]).trimEnd(' ', '\t')
                if (line != findLines[j]) {
                    matched = false
                    break
                }
            }
            if (matched) {
                count++
                if (count > 1) return null
                matchStart = spans[i].start
                matchEnd = spans[i + findLines.size - 1].contentEnd - 1
            }
        }
        return if (count == 1) matchStart..matchEnd else null
    }

    private fun matchIgnoringLineIndent(
        content: String,
        find: String
    ): IntRange? {
        val spans = splitLineSpans(content)
        val findLines = find.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (findLines.isEmpty() || spans.isEmpty()) return null
        var matchStart = -1
        var matchEnd = -1
        var count = 0
        for (i in spans.indices) {
            if (lineText(content, spans[i]).trim() != findLines[0]) continue
            var j = 0
            var k = i
            while (k < spans.size && j < findLines.size) {
                val line = lineText(content, spans[k]).trim()
                if (line.isEmpty()) {
                    k++
                    continue
                }
                if (line != findLines[j]) break
                j++
                k++
            }
            if (j == findLines.size) {
                count++
                if (count > 1) return null
                matchStart = spans[i].start
                matchEnd = spans[k - 1].contentEnd - 1
            }
        }
        return if (count == 1) matchStart..matchEnd else null
    }

    private fun lineIndentAt(content: String, lineStart: Int): String {
        var i = lineStart
        while (i < content.length &&
            (content[i] == ' ' || content[i] == '\t')
        ) {
            i++
        }
        return content.substring(lineStart, i)
    }

    private fun alignReplacement(replace: String, indent: String): String {
        // 상대 들여쓰기를 유지합니다. 줄마다 trim하면 중첩 블록 구조가 깨집니다.
        val rawLines = replace.lines()
        val minIndent = rawLines
            .filter { it.isNotBlank() }
            .minOfOrNull { line -> line.takeWhile { it == ' ' }.length } ?: 0
        return rawLines.map { line ->
            if (line.isBlank()) line
            else indent + line.drop(minIndent)
        }.joinToString("\n")
    }

    fun parseFiles(text: String): List<FileBlock> {
        // 문서 순서대로 합쳐야 FILE 뒤 PATCH, PATCH 뒤 FILE의 뜻이
        // 유지됩니다. 예전에는 PATCH를 먼저 모아 순서와 무관하게
        // FILE이 PATCH를 덮어썼습니다.
        val positioned = mutableListOf<Pair<Int, FileBlock>>()
        val patchStarts = PATCH_START_REGEX.findAll(text).toList()
        val fileStarts = FILE_START_REGEX.findAll(text).toList()
        // END가 빠진 블록이 다음 블록(종류 무관) 헤더까지 삼키지 않게,
        // 유효한 경로를 가진 가장 가까운 다음 헤더에서 본문을 자릅니다.
        // 프롬프트 템플릿 헤더(한글·공백 경로)는 경계로 치지 않습니다.
        val headerStarts = (patchStarts + fileStarts)
            .filter { isValidHeader(it) }
            .map { it.range.first }
            .sorted()
        fun bodyEnd(from: Int): Int =
            headerStarts.firstOrNull { it > from } ?: text.length
        for (match in patchStarts) {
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
                positioned.add(
                    match.range.first to FileBlock(
                        path, PATCH_MARKER + find + "\u0000" + replace
                    )
                )
            }
        }
        // END 표시가 빠져도 다음 FILE 표시까지를 내용으로 봅니다.
        for (match in fileStarts) {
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
            positioned.add(match.range.first to FileBlock(path, content))
        }
        // 코드펜스로만 온 파일도 함께 건집니다. 예전에는 FILE/PATCH가
        // 하나라도 있으면 펜스 파일을 전부 버려, 형식이 섞인 응답에서
        // 뒷파일이 사라졌습니다. 이미 받은 경로와 블록 본문 안 펜스는
        // 제외합니다.
        val knownPaths = positioned.map { it.second.path }.toSet()
        positioned.addAll(
            parseFencedFiles(text, protectedRanges(text), knownPaths)
        )
        // 같은 경로가 여러 번 나오면 문서 순서대로 합칩니다.
        // PATCH끼리는 이어 붙이고, FILE 뒤 PATCH는 그 파일에 적용하며,
        // PATCH 뒤 FILE은 전체 내용이 우선합니다.
        val byPath = LinkedHashMap<String, FileBlock>()
        for ((_, block) in positioned.sortedBy { it.first }) {
            val prev = byPath[block.path]
            byPath[block.path] = when {
                prev == null -> block
                prev.content.startsWith(PATCH_MARKER) &&
                    block.content.startsWith(PATCH_MARKER) ->
                    FileBlock(
                        block.path,
                        mergePatchContent(prev.content, block.content)
                    )
                !prev.content.startsWith(PATCH_MARKER) &&
                    block.content.startsWith(PATCH_MARKER) ->
                    FileBlock(
                        block.path,
                        applyPatchAuto(prev.content, block.content)
                    )
                else -> block
            }
        }
        return byPath.values.toList()
    }

    /**
     * 형식을 지키지 않고 코드펜스로 출력한 경우의 폴백.
     * 펜스 바로 앞부분에서 파일 경로를 찾아 연결합니다.
     */
    private fun parseFencedFiles(
        text: String,
        protected: List<IntRange>,
        knownPaths: Set<String>
    ): List<Pair<Int, FileBlock>> {
        val result = mutableListOf<Pair<Int, FileBlock>>()
        for (match in FENCE_REGEX.findAll(text)) {
            if (protected.any { match.range.first in it }) continue
            val content = match.groupValues[1]
            if (content.isBlank()) continue
            val before = text.substring(
                maxOf(0, match.range.first - 400),
                match.range.first
            )
            val pathMatch = PATH_REGEX.findAll(before).lastOrNull() ?: continue
            val path = normalizePath(pathMatch.groupValues[1]) ?: continue
            if (path in knownPaths) continue
            // 경로가 펜스에서 너무 멀면 다른 파일 설명일 수 있어 제외
            if (before.length - pathMatch.range.last > 200) continue
            var body = content
            if (!body.endsWith("\n")) body += "\n"
            result.add(match.range.first to FileBlock(path, body))
        }
        return result
    }

    fun parseCmds(text: String): List<CmdBlock> {
        val protected = protectedRanges(text)
        val result = mutableListOf<CmdBlock>()
        for (match in CMD_REGEX.findAll(text)) {
            // FILE/PATCH 본문 속 CMD 예시는 명령이 아닙니다.
            if (protected.any { match.range.first in it }) continue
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
