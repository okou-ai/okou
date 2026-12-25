package ai.okou.android

import org.junit.Assert.*

// Only group observations of settled state. Actions and waits need separate assertions.
fun assertAllNull(vararg values: Any?) = values.forEachIndexed { index, value ->
    assertNull("Value ${index + 1}", value)
}

fun assertAllTrue(vararg conditions: Boolean) = conditions.forEachIndexed { index, condition ->
    assertTrue("Condition ${index + 1}", condition)
}

fun assertAllFalse(vararg conditions: Boolean) = conditions.forEachIndexed { index, condition ->
    assertFalse("Condition ${index + 1}", condition)
}

fun assertEachCount(expected: Int, vararg counts: Int) = counts.forEachIndexed { index, count ->
    assertEquals("Count ${index + 1}", expected, count)
}
