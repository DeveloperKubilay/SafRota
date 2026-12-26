package com.safrota.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportTest {
    @Test fun `bildirim hata iletisindeki adresi tasimaz`() {
        val t = Report.text("0.1.0", "X", "15", "İstanbul", Report.trace(IllegalStateException("from=40.99,29.02", RuntimeException("Ev adresi"))))
        assertTrue("IllegalStateException" in t && "RuntimeException" in t)
        assertFalse("40.99" in t || "Ev adresi" in t)
    }
}
