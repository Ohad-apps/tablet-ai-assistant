package com.ohadapps.assistant

import com.ohadapps.assistant.files.AttachmentKind
import com.ohadapps.assistant.files.attachmentContextBlock
import com.ohadapps.assistant.files.attachmentKind
import com.ohadapps.assistant.files.looksLikeSystemPath
import com.ohadapps.assistant.files.safeFileName
import com.ohadapps.assistant.files.truncateForContext
import org.junit.Assert.*
import org.junit.Test

class Stage3FilesTest {
    @Test fun kinds() {
        assertEquals(AttachmentKind.TEXT, attachmentKind("text/plain", "a.bin"))
        assertEquals(AttachmentKind.TEXT, attachmentKind("", "notes.md"))
        assertEquals(AttachmentKind.TEXT, attachmentKind("application/json", "x"))
        assertEquals(AttachmentKind.IMAGE, attachmentKind("image/png", "x"))
        assertEquals(AttachmentKind.IMAGE, attachmentKind("", "photo.JPG"))
        assertEquals(AttachmentKind.PDF, attachmentKind("application/pdf", "x"))
        assertEquals(AttachmentKind.PDF, attachmentKind("", "doc.pdf"))
        assertEquals(AttachmentKind.OTHER, attachmentKind("application/zip", "a.zip"))
    }
    @Test fun safeNamesNoTraversal() {
        assertEquals("passwd.txt", safeFileName("../../etc/passwd"))
        assertEquals("b.txt", safeFileName("a/b.txt"))
        assertEquals("קובץ.txt", safeFileName("   "))
        assertEquals("report.txt", safeFileName("report"))
        assertFalse(safeFileName("..\\..\\evil.txt").contains("\\"))
        assertFalse(safeFileName(".hidden").startsWith("."))
    }
    @Test fun truncationHonest() {
        assertEquals("abc", truncateForContext("abc", 10))
        val cut = truncateForContext("א".repeat(50), 10)
        assertTrue(cut.contains("נחתך"))
        assertTrue(cut.length < 80)
    }
    @Test fun pdfBlockHonestNoInventedText() {
        val block = attachmentContextBlock("doc.pdf", AttachmentKind.PDF, "secret")
        assertTrue(block.contains("אין באפליקציה חילוץ טקסט"))
        assertFalse(block.contains("secret"))
        val img = attachmentContextBlock("p.jpg", AttachmentKind.IMAGE, null)
        assertTrue(img.contains("לא זמין"))
    }
    @Test fun systemPathsRefused() {
        assertTrue(looksLikeSystemPath("/system/build.prop"))
        assertTrue(looksLikeSystemPath("../secret"))
        assertTrue(looksLikeSystemPath("/data/data/x"))
        assertFalse(looksLikeSystemPath("הערות.txt"))
    }
}
