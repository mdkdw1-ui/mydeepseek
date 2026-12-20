package com.dsa.nativeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileBlockParserTest {

    // ----- 1. PATCH 3단계 퍼지 매칭 -----

    @Test
    fun exactMatchReplacesImmediately() {
        val content = "val a = 1\nval b = 2\n"
        val result = FileBlockParser.applyPatchSmart(content, "val a = 1", "val a = 10")
        assertEquals(FileBlockParser.PatchMatchType.EXACT, result.matchType)
        assertTrue(result.applied)
        assertEquals("val a = 10\nval b = 2\n", result.content)
    }

    @Test
    fun exactMatchReplacesFirstOccurrenceLikeBefore() {
        val content = "val x = 1\nval x = 1\n"
        val result = FileBlockParser.applyPatchSmart(content, "val x = 1", "val x = 2")
        assertEquals(FileBlockParser.PatchMatchType.EXACT, result.matchType)
        assertEquals("val x = 2\nval x = 1\n", result.content)
    }

    @Test
    fun trailingWhitespaceIgnoredWhenUnique() {
        val content = "fun main() {   \n    println(\"hi\")\t\n}\n"
        val find = "fun main() {\n    println(\"hi\")\n}"
        val replace = "fun main() {\n    println(\"hello\")\n}"
        val result = FileBlockParser.applyPatchSmart(content, find, replace)
        assertEquals(FileBlockParser.PatchMatchType.TRAILING_WHITESPACE, result.matchType)
        assertEquals("fun main() {\n    println(\"hello\")\n}\n", result.content)
    }

    @Test
    fun trailingWhitespaceTierDoesNotIgnoreLeadingIndent() {
        val content = "class A {\n    fun x() {\n        val a = 1   \n    }\n}\n"
        val find = "fun x() {\n    val a = 1\n}"
        val replace = "fun x() {\n    val a = 2\n}"
        val result = FileBlockParser.applyPatchSmart(content, find, replace)
        // 들여쓰기가 다르므로 줄 끝 공백 단계가 아니라 들여쓰기 무시 단계에서 적용된다.
        assertEquals(FileBlockParser.PatchMatchType.TRIMMED_INDENT, result.matchType)
        assertEquals(
            "class A {\n    fun x() {\n        val a = 2\n    }\n}\n",
            result.content
        )
    }

    @Test
    fun trailingWhitespaceAmbiguousRejected() {
        val content = "fun a() {  \n    x()   \n}\n\nfun a() { \n    x()  \n}\n"
        val find = "fun a() {\n    x()\n}"
        val result = FileBlockParser.applyPatchSmart(content, find, "fun a() {\n    y()\n}")
        assertNull(result.matchType)
        assertFalse(result.applied)
        assertEquals(content, result.content)
    }

    @Test
    fun indentIgnoredUniqueAndRelativeIndentPreserved() {
        val content = "class A {\n    fun x() {\n        val a = 1\n        val b = 2\n    }\n}\n"
        val find = "fun x() {\n  val a = 1\n  val b = 2\n}"
        val replace = "fun x() {\n    val a = 10\n    val b = 20\n}"
        val result = FileBlockParser.applyPatchSmart(content, find, replace)
        assertEquals(FileBlockParser.PatchMatchType.TRIMMED_INDENT, result.matchType)
        assertEquals(
            "class A {\n    fun x() {\n        val a = 10\n        val b = 20\n    }\n}\n",
            result.content
        )
    }

    @Test
    fun indentIgnoredAmbiguousRejected() {
        val content = "class A {\n    fun x() {\n        val a = 1\n        val b = 2\n    }\n}\n\n" +
            "class B {\n    fun x() {\n        val a = 1\n        val b = 2\n    }\n}\n"
        val find = "fun x() {\n  val a = 1\n  val b = 2\n}"
        val result = FileBlockParser.applyPatchSmart(content, find, "fun x() {\n  val a = 9\n}")
        assertNull(result.matchType)
        assertEquals(content, result.content)
    }

    @Test
    fun zeroMatchRejected() {
        val content = "val a = 1\n"
        val result = FileBlockParser.applyPatchSmart(content, "val z = 9", "val z = 10")
        assertFalse(result.applied)
        assertEquals(content, result.content)
    }

    @Test
    fun applyPatchExactStillRequiresExactMatch() {
        val content = "fun a() {  \n    x()   \n}\n"
        val patch = FileBlockParser.PATCH_MARKER + "fun a() {\n    x()\n}" +
            "\u0000" + "fun a() {\n    y()\n}"
        assertEquals(content, FileBlockParser.applyPatchExact(content, patch))
    }

    @Test
    fun applyPatchAutoUsesFuzzyForMultipleSegments() {
        val content = "fun a() {  \n    x()   \n}\nval b = 1\n"
        val part1 = FileBlockParser.PATCH_MARKER +
            "fun a() {\n    x()\n}" + "\u0000" + "fun a() {\n    y()\n}"
        val part2 = FileBlockParser.PATCH_MARKER +
            "val b = 1" + "\u0000" + "val b = 2"
        val patch = part1 + "\u0001" + part2
        assertEquals(
            "fun a() {\n    y()\n}\nval b = 2\n",
            FileBlockParser.applyPatchAuto(content, patch)
        )
    }

    // ----- 2. parseFiles / parseCmds 기존 동작(회귀) -----

    @Test
    fun parseFileBlockAndStripStandaloneDone() {
        val text = "===FILE: app/src/main/java/com/dsa/nativeapp/A.kt===\n" +
            "fun main() {\n    println(\"hi\")\n}\n===END===\nDONE"
        val files = FileBlockParser.parseFiles(text)
        assertEquals(1, files.size)
        assertEquals("app/src/main/java/com/dsa/nativeapp/A.kt", files[0].path)
        assertEquals("fun main() {\n    println(\"hi\")\n}\n", files[0].content)
    }

    @Test
    fun parseFileEqualsVariantAndSpaces() {
        val text = "== FILE : app/src/main/java/com/dsa/nativeapp/B.kt ==\n" +
            "val x = 1\n== END =="
        val files = FileBlockParser.parseFiles(text)
        assertEquals(1, files.size)
        assertEquals("app/src/main/java/com/dsa/nativeapp/B.kt", files[0].path)
        assertEquals("val x = 1\n", files[0].content)
    }

    @Test
    fun endMarkerInsideCodeLineDoesNotCutFile() {
        val text = "===FILE: app/src/main/java/com/dsa/nativeapp/C.kt===\n" +
            "val marker = \"===END===\"\n" +
            "val end = \"===END===\"\n" +
            "===END==="
        val files = FileBlockParser.parseFiles(text)
        assertEquals(1, files.size)
        assertEquals(
            "val marker = \"===END===\"\nval end = \"===END===\"\n",
            files[0].content
        )
    }

    @Test
    fun fileWithoutEndKeepsMiddleDoneAndStripsOnlyLastDone() {
        val text = "===FILE: app/src/main/java/com/dsa/nativeapp/E.kt===\n" +
            "enum class Mode {\n    DONE,\n    RUNNING\n}\n" +
            "val a = 1\nDONE\nval b = 2\nDONE"
        val files = FileBlockParser.parseFiles(text)
        assertEquals(1, files.size)
        assertEquals(
            "enum class Mode {\n    DONE,\n    RUNNING\n}\n" +
                "val a = 1\nDONE\nval b = 2\n",
            files[0].content
        )
    }

    @Test
    fun fileThenPatchMergesInDocumentOrder() {
        val text = "===FILE: app/src/main/java/com/dsa/nativeapp/F.kt===\n" +
            "fun a() {\n    val x = 1\n}\n===END===\n" +
            "===PATCH: app/src/main/java/com/dsa/nativeapp/F.kt===\n" +
            "---찾기---\nfun a() {\n    val x = 1\n}\n" +
            "---바꾸기---\nfun a() {\n    val x = 2\n}\n===END==="
        val files = FileBlockParser.parseFiles(text)
        assertEquals(1, files.size)
        assertEquals("fun a() {\n    val x = 2\n}\n", files[0].content)
    }

    @Test
    fun fileThenPatchFuzzyIndentMergesThroughParser() {
        val text = "===FILE: app/src/main/java/com/dsa/nativeapp/F.kt===\n" +
            "fun a() {\n        val x = 1\n}\n===END===\n" +
            "===PATCH: app/src/main/java/com/dsa/nativeapp/F.kt===\n" +
            "---찾기---\nfun a() {\n    val x = 1\n}\n" +
            "---바꾸기---\nfun a() {\n    val x = 2\n}\n===END==="
        val files = FileBlockParser.parseFiles(text)
        assertEquals(1, files.size)
        assertEquals("fun a() {\n    val x = 2\n}\n", files[0].content)
    }

    @Test
    fun patchThenFileKeepsFullFile() {
        val text = "===PATCH: app/src/main/java/com/dsa/nativeapp/F.kt===\n" +
            "---찾기---\nval x = 1\n---바꾸기---\nval x = 2\n===END===\n" +
            "===FILE: app/src/main/java/com/dsa/nativeapp/F.kt===\n" +
            "val x = 100\n===END==="
        val files = FileBlockParser.parseFiles(text)
        assertEquals(1, files.size)
        assertEquals("val x = 100\n", files[0].content)
    }

    @Test
    fun patchWithMultiplePairsAndEndMarkersParsesBoth() {
        val text = "===PATCH: app/src/main/java/com/dsa/nativeapp/P.kt===\n" +
            "---찾기---\nval a = 1\n---바꾸기---\nval a = 2\n===END===\n" +
            "---찾기---\nval b = 1\n---바꾸기---\nval b = 2\n===END==="
        val files = FileBlockParser.parseFiles(text)
        assertEquals(1, files.size)
        assertTrue(files[0].content.startsWith(FileBlockParser.PATCH_MARKER))
        assertEquals(
            "val a = 2\nval b = 2\n",
            FileBlockParser.applyPatchAuto("val a = 1\nval b = 1\n", files[0].content)
        )
    }

    @Test
    fun mergePatchContentReplacesSameFindWithLatest() {
        val first = FileBlockParser.PATCH_MARKER + "a" + "\u0000" + "1"
        val second = FileBlockParser.PATCH_MARKER + "b" + "\u0000" + "2"
        val dup = FileBlockParser.PATCH_MARKER + "a" + "\u0000" + "9"
        val merged = FileBlockParser.mergePatchContent(first + "\u0001" + second, dup)
        assertEquals(
            "9\n2\n",
            FileBlockParser.applyPatchAuto("a\nb\n", merged)
        )
    }

    @Test
    fun patchWithoutEndDoesNotSwallowNextFile() {
        val text = "===PATCH: app/src/main/java/com/dsa/nativeapp/P.kt===\n" +
            "---찾기---\nval old = 1\n---바꾸기---\nval old = 2\n" +
            "===FILE: app/src/main/java/com/dsa/nativeapp/Q.kt===\n" +
            "val q = 1\n===END==="
        val files = FileBlockParser.parseFiles(text)
        assertEquals(2, files.size)
        val q = files.first { it.path.endsWith("Q.kt") }
        assertEquals("val q = 1\n", q.content)
        val p = files.first { it.path.endsWith("P.kt") }
        assertEquals(
            "val old = 2\n",
            FileBlockParser.applyPatchAuto("val old = 1\n", p.content)
        )
    }

    @Test
    fun patchReplaceStripsTrailingDoneWhenEndMissing() {
        val text = "===PATCH: app/src/main/java/com/dsa/nativeapp/R.kt===\n" +
            "---찾기---\nval a = 1\n---바꾸기---\nval a = 2\nDONE"
        val files = FileBlockParser.parseFiles(text)
        assertEquals(1, files.size)
        assertEquals(
            "val a = 2\n",
            FileBlockParser.applyPatchAuto("val a = 1\n", files[0].content)
        )
    }

    @Test
    fun cmdInsideFileBlockIgnoredAndEarlierCmdParsed() {
        val text = "===CMD===\necho before\n===END===\n" +
            "===FILE: app/src/main/java/com/dsa/nativeapp/G.kt===\n" +
            "===CMD===\necho inside\n===END===\n"
        val cmds = FileBlockParser.parseCmds(text)
        assertEquals(1, cmds.size)
        assertEquals("echo before", cmds[0].command)
        val files = FileBlockParser.parseFiles(text)
        assertEquals(1, files.size)
        assertEquals("app/src/main/java/com/dsa/nativeapp/G.kt", files[0].path)
        assertNotNull(files[0].content)
    }

    @Test
    fun fencedFileFallbackStillParsesWithPatchPresent() {
        val text = "===PATCH: app/src/main/java/com/dsa/nativeapp/S.kt===\n" +
            "---찾기---\nval s = 1\n---바꾸기---\nval s = 2\n===END===\n" +
            "app/src/main/java/com/dsa/nativeapp/T.kt\n```kotlin\nval t = 1\n```"
        val files = FileBlockParser.parseFiles(text)
        val t = files.first { it.path.endsWith("T.kt") }
        assertEquals("val t = 1\n", t.content)
    }
}
