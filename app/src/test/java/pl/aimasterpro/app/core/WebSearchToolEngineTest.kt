package pl.aimasterpro.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebSearchToolEngineTest {
    @Test fun searchIntentRecognizesFactualQuestionsAndCurrentInformation() {
        assertTrue(WebSearchToolEngine.shouldSearch("Co to jest protokół OAuth 2.0?"))
        assertTrue(WebSearchToolEngine.shouldSearch("Wyszukaj aktualne informacje o Open-Meteo"))
        assertTrue(WebSearchToolEngine.shouldSearch("Ile kosztuje Redmi 13C?"))
        assertTrue(WebSearchToolEngine.shouldSearch("Podaj mi specyfikację Redmi 13C"))
        assertTrue(WebSearchToolEngine.shouldSearch("Pokaż najnowsze informacje o Open-Meteo"))
    }

    @Test fun searchSkipsWeatherCreativeAndLocalCodeTasks() {
        assertFalse(WebSearchToolEngine.shouldSearch("Jaka będzie pogoda jutro w Witnicy?"))
        assertFalse(WebSearchToolEngine.shouldSearch("Napisz piosenkę o treningu i motywacji"))
        assertFalse(WebSearchToolEngine.shouldSearch("Napraw kod w repozytorium AiFORTeca"))
    }

    @Test fun parsesDuckDuckGoResultsAndStripsMarkup() {
        val html = """
            <div class="result">
              <a class="result__a" href="https://example.com/article">Przykładowy <b>artykuł</b></a>
              <div class="result__snippet">Opis &amp; szczegóły <b>źródła</b>.</div>
            </div>
        """.trimIndent()
        val results = WebSearchToolEngine.parseDuckDuckGoHtml(html)
        assertEquals(1, results.size)
        assertEquals("Przykładowy artykuł", results[0].title)
        assertEquals("https://example.com/article", results[0].url)
        assertEquals("Opis & szczegóły źródła.", results[0].snippet)
    }

    @Test fun rejectsUnsafeAndMalformedResultUrls() {
        assertNull(WebSearchToolEngine.normalizeResultUrl("javascript:alert(1)"))
        assertNull(WebSearchToolEngine.normalizeResultUrl("https://localhost/private"))
        assertNull(WebSearchToolEngine.normalizeResultUrl("not a url"))
        assertEquals("https://example.com/path", WebSearchToolEngine.normalizeResultUrl("https://example.com/path"))
    }
}
