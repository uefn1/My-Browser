package com.uefn.mybrowser

import org.junit.Assert.assertEquals
import org.junit.Test

class BrowserScriptEnginePowerTest {
    private fun evaluateIntoBody(expression: String): String {
        val root = DomElement("#document")
        val html = DomElement("html")
        val body = DomElement("body")
        root.appendChild(html)
        html.appendChild(body)
        val document = BrowserDocument(root, "test")
        BrowserScriptEngine.execute("document.body.textContent = $expression;", document)
        return body.getTextContent()
    }

    @Test
    fun unaryMinusHasLowerPrecedenceThanExponentiation() {
        assertEquals("-4.0", evaluateIntoBody("-2 ** 2"))
    }

    @Test
    fun exponentiationAcceptsUnaryMinusOnRightOperand() {
        assertEquals("0.25", evaluateIntoBody("2 ** -2"))
    }

    @Test
    fun exponentiationIsRightAssociative() {
        assertEquals("512.0", evaluateIntoBody("2 ** 3 ** 2"))
    }

    @Test
    fun parenthesizedNegativeBaseRemainsNegative() {
        assertEquals("4.0", evaluateIntoBody("(-2) ** 2"))
    }
}
