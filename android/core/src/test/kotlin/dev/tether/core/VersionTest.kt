package dev.tether.core

import dev.tether.core.model.Version
import org.junit.Assert.*
import org.junit.Test

class VersionTest {
    @Test fun `숫자로 비교하고 읽을 수 없으면 판단하지 않는다`() {
        assertTrue(Version.lower("0.1.9", "0.1.10")); assertTrue(Version.lower("0.9.9", "1.0.0"))
        assertFalse(Version.lower("0.1.3", "0.1.3")); assertFalse(Version.lower("0.2.0", "0.1.9"))
        assertTrue(Version.lower("1.0.0-test", "1.0.0")); assertEquals(0, Version.compare("1.0.0+a", "1.0.0"))
        for (bad in listOf("", "1.0", "test", "1.x.0", "1.0.0.0")) { assertNull(bad, Version.compare(bad, "1.0.0")); assertFalse(Version.lower(bad, "1.0.0")) }
    }
}
