package com.ohadapps.assistant

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SpeedTest {
    @Test fun apiBaseDedupsV1() {
        assertEquals("https://x.example/v1", apiBase("https://x.example/v1"))
        assertEquals("https://x.example/v1", apiBase("https://x.example/v1/v1/"))
        assertEquals("https://x.example/v1", apiBase("https://x.example"))
        assertEquals("https://x.example/v1", apiBase("https://x.example/v1/chat/completions"))
        assertEquals("https://x.example/v1", apiBase("https://x.example/v1/models"))
    }
    @Test fun simpleOneStepSkipsPlanning() {
        assertTrue(isSimpleOneStep("פתח יוטיוב"))
        assertTrue(isSimpleOneStep("open notes"))
        assertFalse(isSimpleOneStep("צור פתק עם כותרת בדיקה"))
        assertFalse(isSimpleOneStep("פתח פתקים וכתוב שלום"))
    }
    @Test fun batchValidation() {
        assertNull(validateBatch(listOf("click_element", "type_text")))
        assertNotNull(validateBatch(listOf("click_element")))
        assertNotNull(validateBatch(listOf("click_element", "open_url")))
        assertNotNull(validateBatch(List(6) { "scroll" }))
    }
    @Test fun recipeSafetyAndTrigger() {
        val ok = Recipe("פתח פתקים", listOf("פתח פתקים"), "com.samsung.android.app.notes",
            listOf(JSONObject().put("action", "launch")))
        assertTrue(isSafeRecipe(ok))
        assertEquals(normalizeTrigger("פתח פתקים"), normalizeTrigger(" פתח פתקים! "))
        val bad = Recipe("bank", listOf("bank"), "com.bank.app",
            listOf(JSONObject().put("action", "launch")))
        assertFalse(isSafeRecipe(bad))
        val pixel = Recipe("x", listOf("x"), "com.example",
            listOf(JSONObject().put("action", "click_at")))
        assertFalse(isSafeRecipe(pixel))
    }
}
