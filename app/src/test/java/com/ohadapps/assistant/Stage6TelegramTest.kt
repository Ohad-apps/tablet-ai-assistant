package com.ohadapps.assistant

import org.junit.Assert.*
import org.junit.Test

class Stage6TelegramTest {
    @Test fun commandParsing() {
        assertEquals("projects" to "הבית", parseTelegramCommand("/projects הבית"))
        assertEquals("status" to "", parseTelegramCommand("/status@MyBot"))
        assertEquals("auto" to "off", parseTelegramCommand("  /auto off "))
        assertNull(parseTelegramCommand("שלום /status"))
        assertNull(parseTelegramCommand("/"))
        assertNull(parseTelegramCommand("בקשה חופשית"))
    }
    @Test fun sendFileRequestNarrow() {
        assertEquals("הערות.txt", parseSendFileRequest("תשלח לי את הקובץ הערות.txt"))
        assertEquals("דוח סופי.pdf", parseSendFileRequest("שלח לי את הקובץ דוח סופי.pdf"))
        assertEquals("notes.md", parseSendFileRequest("תשלח את notes.md"))
        // Ordinary requests must still reach the agent.
        assertNull(parseSendFileRequest("שלח לי הודעה לאמא"))
        assertNull(parseSendFileRequest("תשלח את הילדים לבית ספר"))
        assertNull(parseSendFileRequest("מה מזג האוויר"))
    }
    @Test fun projectMatching() {
        val names = listOf("הבית", "עבודה", "בית ספר")
        assertEquals(0, findProjectIndex(names, "הבית"))
        assertEquals(1, findProjectIndex(names, "עבוד"))
        assertEquals(-2, findProjectIndex(names, "בית"))
        assertEquals(-1, findProjectIndex(names, "אין כזה"))
        assertEquals(-1, findProjectIndex(names, "  "))
    }
    @Test fun incomingFileFilter() {
        assertNull(incomingFileRejection("notes.txt", 1_000))
        assertNull(incomingFileRejection("photo.jpg", 5_000_000))
        assertNull(incomingFileRejection("doc.pdf", 0))
        assertNotNull(incomingFileRejection("evil.apk", 1_000))
        assertNotNull(incomingFileRejection("evil.EXE", 1_000))
        assertNotNull(incomingFileRejection("big.zip", MAX_TG_DOWNLOAD_BYTES + 1))
        assertNull(uploadRejection(MAX_TG_UPLOAD_BYTES))
        assertNotNull(uploadRejection(MAX_TG_UPLOAD_BYTES + 1))
    }
    @Test fun largestPhotoPicked() {
        val sizes = listOf(
            Triple(90, 90, 1_000L), Triple(800, 600, 90_000L),
            Triple(320, 240, 20_000L))
        assertEquals(1, largestPhotoIndex(sizes))
        // No file_size: fall back to pixel area.
        assertEquals(1, largestPhotoIndex(listOf(
            Triple(90, 90, 0L), Triple(800, 600, 0L))))
        assertEquals(-1, largestPhotoIndex(emptyList()))
    }
    @Test fun helpAndModelsText() {
        val help = telegramHelpText()
        TELEGRAM_COMMANDS.forEach { (cmd, _) -> assertTrue(help.contains("/$cmd")) }
        assertEquals(TELEGRAM_COMMANDS.size,
            TELEGRAM_COMMANDS.map { it.first }.distinct().size)
        val models = modelsStatusText(auto = true, codeMode = false,
            roles = listOf("טקסט מהיר" to "m1", "קוד" to "m2"))
        assertTrue(models.contains("m1") && models.contains("אוטומטית: דלוקה"))
        assertTrue(models.contains("מצב קוד: כבוי"))
        assertTrue(VOICE_UNSUPPORTED_TEXT.contains("לא נתמכות"))
    }
}
