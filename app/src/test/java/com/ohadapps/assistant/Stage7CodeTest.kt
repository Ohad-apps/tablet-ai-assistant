package com.ohadapps.assistant

import com.ohadapps.assistant.llm.ModelRole
import com.ohadapps.assistant.llm.textRoleFor
import com.ohadapps.assistant.ui.CodeSegment
import com.ohadapps.assistant.ui.codeFileName
import com.ohadapps.assistant.ui.codeModePromptBlock
import com.ohadapps.assistant.ui.hasCodeBlock
import com.ohadapps.assistant.ui.parseCodeBlocks
import org.junit.Assert.*
import org.junit.Test

class Stage7CodeTest {
    @Test fun parsesFencedBlocks() {
        val segs = parseCodeBlocks("הנה:\n```kotlin\nfun main() {}\n```\nסוף")
        assertEquals(3, segs.size)
        assertEquals(CodeSegment.Text("הנה:"), segs[0])
        assertEquals(CodeSegment.Code("kotlin", "fun main() {}"), segs[1])
        assertEquals(CodeSegment.Text("סוף"), segs[2])
    }
    @Test fun unclosedFenceStillCode() {
        val segs = parseCodeBlocks("```python\nprint(1)")
        assertEquals(listOf(CodeSegment.Code("python", "print(1)")), segs)
    }
    @Test fun plainTextUntouched() {
        assertEquals(listOf(CodeSegment.Text("שלום עולם")),
            parseCodeBlocks("שלום עולם"))
        assertFalse(hasCodeBlock("אין כאן קוד"))
        assertTrue(hasCodeBlock("```\nx\n```"))
        val noLang = parseCodeBlocks("```\nx = 1\n```")
        assertEquals(CodeSegment.Code("", "x = 1"), noLang[0])
    }
    @Test fun multipleBlocksAndNames() {
        val segs = parseCodeBlocks("```js\na()\n```\nוגם\n```css\nb{}\n```")
        assertEquals(3, segs.size)
        assertEquals("code.kt", codeFileName("kotlin"))
        assertEquals("code.py", codeFileName("Python"))
        assertEquals("code-2.js", codeFileName("javascript", 2))
        assertEquals("code.txt", codeFileName(""))
        assertEquals("code.txt", codeFileName("brainfuck"))
    }
    @Test fun codeModeRoutingAndPrompt() {
        assertEquals(ModelRole.CODE, textRoleFor(codeMode = true, historyChars = 10))
        assertEquals(ModelRole.CODE, textRoleFor(codeMode = true, historyChars = 99_999))
        assertEquals(ModelRole.TEXT, textRoleFor(codeMode = false, historyChars = 10))
        val prompt = codeModePromptBlock()
        assertTrue(prompt.contains("בלוק מגודר"))
        assertTrue(prompt.contains("אין באפליקציה IDE"))
    }
}
