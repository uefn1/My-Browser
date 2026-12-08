package com.uefn.mybrowser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class BrowserScriptEnginePowerTest {
    private fun evaluateIntoBody(expression: String): String =
        executeIntoBody("document.body.textContent = $expression;")

    private fun executeIntoBody(script: String): String {
        val root = DomElement("#document")
        val html = DomElement("html")
        val body = DomElement("body")
        root.appendChild(html)
        html.appendChild(body)
        val document = BrowserDocument(root, "test")
        BrowserScriptEngine.execute(script, document)
        return body.getTextContent()
    }

    @Test
    fun hotNumericFunctionDeoptimizesWhenCapturedValueChangesType() {
        assertEquals(
            "value4.0",
            executeIntoBody("let prefix = 1; function combine(value) { return prefix + value; } combine(1); combine(2); combine(3); prefix = 'value'; document.body.textContent = combine(4);")
        )
    }

    @Test
    fun nativeNumericTierPreservesNaNAsAValidNumericResult() {
        assertEquals(
            "true:NaN",
            executeIntoBody("function ratio(x) { return x / x; } ratio(1); ratio(2); ratio(3); document.body.textContent = (ratio(0) !== ratio(0)) + ':' + (ratio(0) + '');")
        )
    }

    @Test
    fun nativeComparisonTierPreservesBooleanAndNaNSemantics() {
        assertEquals(
            "false:true:false:true",
            executeIntoBody("function less(a, b) { return a < b; } function atMost(a, b) { return a <= b; } less(3, 2); less(4, 2); less(5, 2); atMost(3, 2); atMost(4, 2); atMost(5, 2); document.body.textContent = less(NaN, 2) + ':' + less(1, 2) + ':' + atMost(NaN, 2) + ':' + atMost(2, 2);")
        )
    }

    @Test
    fun nativeComparisonResultsCanFeedFollowingNumericOperations() {
        assertEquals(
            "14.0:1.0",
            executeIntoBody("function score(x) { return (x > 2) * 10 + x; } score(1); score(2); score(3); document.body.textContent = score(4) + ':' + score(1);")
        )
    }

    @Test
    fun numericFastPathRecoversAfterTaggedTypeFallback() {
        assertEquals(
            "3.0:1.0joined:6.0",
            executeIntoBody("let left = 1; let right = 2; function sum() { return left + right; } sum(); sum(); sum(); let first = sum(); right = 'joined'; let second = sum(); right = 5; document.body.textContent = first + ':' + second + ':' + sum();")
        )
    }

    @Test
    fun numericFastPathPreservesArithmeticAndComparisonResults() {
        assertEquals(
            "45.0:true",
            executeIntoBody("let total = 0; for (let i = 0; i < 10; i++) { total = total + i; } document.body.textContent = total + ':' + (total === 45);")
        )
    }

    @Test
    fun hotNumericFunctionCompilesLogicalNotForNumericInputs() {
        assertEquals(
            "true:true:true:false",
            executeIntoBody("function invert(x) { return !(x * x); } invert(1); invert(2); invert(3); document.body.textContent = invert(0) + ':' + invert(-0) + ':' + invert(NaN) + ':' + invert(2);")
        )
    }

    @Test
    fun hotNumericFunctionPreservesUnaryPlusInNativeTier() {
        assertEquals(
            "5.0:-2.0",
            executeIntoBody("function positive(x) { return +x; } positive(1); positive(2); positive(3); document.body.textContent = positive(5) + ':' + positive(-2.0);")
        )
    }

    @Test
    fun nativeTierAcceptsDeepVirtualStacksForRightAssociativeExpressions() {
        assertEquals(
            "1.0",
            executeIntoBody("function deep() { return 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1 ** 1; } deep(); deep(); deep(); document.body.textContent = deep();")
        )
    }

    @Test
    fun nativeNumericLogicalOperatorsPreserveOperandValues() {
        assertEquals("7.0", executeIntoBody(
            "function andValue(a, b) { return a && b; } " +
                "andValue(2, 7); andValue(2, 7); andValue(2, 7); " +
                "document.body.textContent = andValue(2, 7);"
        ))
        assertEquals("7.0", executeIntoBody(
            "function orValue(a, b) { return a || b; } " +
                "orValue(0, 7); orValue(0, 7); orValue(0, 7); " +
                "document.body.textContent = orValue(0, 7);"
        ))
        assertEquals("NaN", executeIntoBody(
            "function nanAnd(a, b) { return a && b; } " +
                "nanAnd(NaN, 7); nanAnd(NaN, 7); nanAnd(NaN, 7); " +
                "document.body.textContent = nanAnd(NaN, 7);"
        ))
    }

    @Test
    fun nativeNumericComparisonsHandleOrderingAndNaN() {
        assertEquals("true", executeIntoBody(
            "function less(a, b) { return a < b; } " +
                "less(2, 3); less(2, 3); less(2, 3); " +
                "document.body.textContent = less(2, 3);"
        ))
        assertEquals("false", executeIntoBody(
            "function lessEqualNaN(a, b) { return a <= b; } " +
                "lessEqualNaN(NaN, 3); lessEqualNaN(NaN, 3); lessEqualNaN(NaN, 3); " +
                "document.body.textContent = lessEqualNaN(NaN, 3);"
        ))
        assertEquals("true", executeIntoBody(
            "function notEqualNaN(a, b) { return a !== b; } " +
                "notEqualNaN(NaN, NaN); notEqualNaN(NaN, NaN); notEqualNaN(NaN, NaN); " +
                "document.body.textContent = notEqualNaN(NaN, NaN);"
        ))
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
    fun findIndexUsesActualIndexForDuplicateValues() {
        assertEquals("1", evaluateIntoBody("[7, 7].findIndex((value, index) => index > 0)"))
    }

    @Test
    fun findReturnsMatchingDuplicateAtActualIndex() {
        assertEquals("8.0", evaluateIntoBody("[7, 8].find((value, index) => index === 1)"))
    }

    @Test
    fun everyUsesActualIndexForDuplicateValues() {
        assertEquals("true", evaluateIntoBody("[7, 7].every((value, index) => index < 2)"))
    }

    @Test
    fun parenthesizedNegativeBaseRemainsNegative() {
        assertEquals("4.0", evaluateIntoBody("(-2) ** 2"))
    }

    @Test
    fun indexOfUsesStrictObjectIdentity() {
        assertEquals("-1", evaluateIntoBody("[{}].indexOf({})"))
    }

    @Test
    fun indexOfHonorsFromIndex() {
        assertEquals("2", evaluateIntoBody("[1, 2, 1].indexOf(1, 1)"))
    }

    @Test
    fun includesUsesSameValueZeroForNaN() {
        assertEquals("true", evaluateIntoBody("[NaN].includes(NaN)"))
    }

    @Test
    fun includesHonorsNegativeFromIndex() {
        assertEquals("true", evaluateIntoBody("[1, 2, 1].includes(1, -1)"))
    }

    @Test
    fun arrayJoinUsesCommaWhenSeparatorIsOmitted() {
        assertEquals("1.0,2.0", evaluateIntoBody("[1, 2].join()"))
    }

    @Test
    fun arrayJoinUsesNullAsExplicitSeparator() {
        assertEquals("1.0null2.0", evaluateIntoBody("[1, 2].join(null)"))
    }

    @Test
    fun arrayJoinTreatsUndefinedSeparatorAsDefaultComma() {
        assertEquals("1.0,2.0", evaluateIntoBody("[1, 2].join(undefined)"))
    }

    @Test
    fun hotNumericFunctionUsesGuardedExpressionTier() {
        assertEquals("16.0", executeIntoBody("function square(x) { return x * x; } var i = 0; var result = 0; while (i < 5) { result = square(i); i++; } document.body.textContent = result;"))
    }

    @Test
    fun repeatedHotLoopCompilesAssignmentsThatCallSpecializedFunctions() {
        assertEquals(
            "16.0",
            executeIntoBody("function square(x) { return x * x; } var i = 0; var result = 0; while (i < 5) { result = square(i); i++; } i = 0; result = 0; while (i < 5) { result = square(i); i++; } document.body.textContent = result;")
        )
    }

    @Test
    fun hotParameterOnlyFunctionRunsWithoutLexicalFrameAndPreservesArguments() {
        assertEquals(
            "86.0:114.0",
            executeIntoBody("function calculate(x) { return ((x + 1) * (x + 2)) + ((x + 3) * (x + 4)); } calculate(1); calculate(2); calculate(3); document.body.textContent = calculate(4) + ':' + calculate(5);")
        )
    }

    @Test
    fun numericFunctionFallsBackWhenArgumentTypeChanges() {
        assertEquals("6.0", executeIntoBody("function twice(x) { return x * 2; } twice(2); twice(3); document.body.textContent = twice('3');"))
    }

    @Test
    fun hotNumericFunctionReusesBytecodeAndReadsUpdatedClosureValues() {
        assertEquals(
            "6.0:8.0",
            executeIntoBody("var factor = 2; function scale(x) { return x * factor; } scale(1); scale(2); var first = scale(3); factor = 4; document.body.textContent = first + ':' + scale(2);")
        )
    }

    @Test
    fun hotNumericFunctionDeoptimizesOnCapturedTypeChangeAndRecovers() {
        assertEquals(
            "8.0:10.0",
            executeIntoBody("var factor = 2; function scale(x) { return x * factor; } scale(1); scale(2); scale(3); factor = '4'; var changed = scale(2); factor = 5; document.body.textContent = changed + ':' + scale(2);")
        )
    }

    @Test
    fun hotFunctionKeepsIndependentSpecializationsForDifferentArgumentTypes() {
        assertEquals(
            "browser",
            executeIntoBody("function identityValue(x) { return x; } identityValue(1); identityValue(2); identityValue(3); identityValue('a'); identityValue('b'); identityValue('c'); document.body.textContent = identityValue('browser');")
        )
    }

    @Test
    fun hotFunctionCompilesIfElseControlFlowAndExecutesOnlySelectedReturnArm() {
        assertEquals(
            "positive:nonpositive",
            executeIntoBody("function classify(x) { if (x > 0) return 'positive'; else return 'nonpositive'; } classify(1); classify(2); classify(3); document.body.textContent = classify(4) + ':' + classify(0);")
        )
    }

    @Test
    fun hotBranchFunctionTracksReturnTypesIndependentlyPerArm() {
        assertEquals(
            "none:5.0",
            executeIntoBody("function formatValue(x) { if (x > 0) return x + 1; else return 'none'; } formatValue(1); formatValue(2); formatValue(3); document.body.textContent = formatValue(-1) + ':' + formatValue(4);")
        )
    }

    @Test
    fun hotBranchFunctionFallsBackToCallFrameForLiveClosureReads() {
        assertEquals(
            "low:high",
            executeIntoBody("var threshold = 3; function classify(x) { if (x > threshold) return 'high'; else return 'low'; } classify(1); classify(2); classify(4); threshold = 5; document.body.textContent = classify(4) + ':' + classify(6);")
        )
    }

    @Test
    fun hotFunctionCompilesElseIfChainAndEvaluatesOnlySelectedArm() {
        assertEquals(
            "small:medium:large",
            executeIntoBody("function size(x) { if (x < 3) return 'small'; else if (x < 7) return 'medium'; else return 'large'; } size(1); size(2); size(8); document.body.textContent = size(2) + ':' + size(5) + ':' + size(9);")
        )
    }

    @Test
    fun hotFunctionBranchingPreservesNumericReturnValues() {
        assertEquals(
            "11.0:19.0",
            executeIntoBody("function offset(x) { if (x > 0) return x + 10; else return x + 20; } offset(1); offset(2); offset(3); document.body.textContent = offset(1) + ':' + offset(-1);")
        )
    }

    @Test
    fun hotFunctionBranchTierKeepsBothNumericArmsIndependent() {
        assertEquals(
            "14.0:15.0",
            executeIntoBody("function offsetAgain(x) { if (x > 0) return x + 10; else return x + 20; } offsetAgain(1); offsetAgain(2); offsetAgain(3); document.body.textContent = offsetAgain(4) + ':' + offsetAgain(5 * -1);")
        )
    }

    @Test
    fun hotFunctionPreservesExplicitNullArguments() {
        assertEquals(
            "true",
            executeIntoBody("function identity(x) { return x; } identity(null); identity(null); identity(null); document.body.textContent = identity(null) === null;")
        )
    }

    @Test
    fun hotFunctionUsesTaggedStringArgumentsAndConcatenation() {
        assertEquals(
            "value:browser",
            executeIntoBody("function label(x) { return 'value:' + x; } label(1); label(2); label(3); document.body.textContent = label('browser');")
        )
    }

    @Test
    fun hotFunctionPreservesOperandReturningLogicalSemantics() {
        assertEquals(
            "0.0:ready",
            executeIntoBody("function choose(x) { return x && 'ready'; } choose(1); choose(2); choose(3); document.body.textContent = choose(0) + ':' + choose(4);")
        )
    }

    @Test
    fun hotFunctionPreservesBooleanComparisonResults() {
        assertEquals(
            "true:false",
            executeIntoBody("function above(x) { return x > 2; } above(1); above(2); above(3); document.body.textContent = above(4) + ':' + above(0);")
        )
    }

    @Test
    fun hotFunctionConstantFoldingPreservesBooleanType() {
        assertEquals(
            "true",
            executeIntoBody("function invert() { return !0; } invert(); invert(); invert(); document.body.textContent = invert();")
        )
    }

    @Test
    fun numericJitOptimizerEliminatesExactMultiplicativeIdentities() {
        assertEquals(
            "12.0:12.0:12.0",
            executeIntoBody("function multiplyLeft(x) { return 1 * x; } function multiplyRight(x) { return x * 1; } function divideOne(x) { return x / 1; } multiplyLeft(12); multiplyRight(12); divideOne(12); document.body.textContent = multiplyLeft(12) + ':' + multiplyRight(12) + ':' + divideOne(12);")
        )
    }

    @Test
    fun numericJitOptimizerKeepsExponentIdentityAndNegativeZeroArithmetic() {
        assertEquals(
            "8.0:0.0",
            executeIntoBody("function powerOne(x) { return x ** 1; } function multiplyOne(x) { return x * 1; } document.body.textContent = powerOne(8) + ':' + multiplyOne(-0);")
        )
    }

    @Test
    fun hotNumericFunctionExecutesNestedExpressionWithReusableStack() {
        assertEquals(
            "86.0",
            executeIntoBody("function calculate(x) { return ((x + 1) * (x + 2)) + ((x + 3) * (x + 4)); } calculate(1); calculate(2); calculate(3); document.body.textContent = calculate(4);")
        )
    }

    @Test
    fun hotNumericLoopConditionRunsWithChangingNumericVariable() {
        assertEquals("5.0", executeIntoBody("var x = 0; while (x < 2 + 3) { x++; } document.body.textContent = x;"))
    }

    @Test
    fun repeatedSimpleWhileLoopTiersUpToTaggedBytecode() {
        assertEquals(
            "4.0",
            executeIntoBody("var i = 0; while (i < 4) { i++; } i = 0; while (i < 4) { i++; } document.body.textContent = i;")
        )
    }

    @Test
    fun repeatedSimpleDoWhileLoopTiersUpWithCompiledUpdate() {
        assertEquals(
            "5.0",
            executeIntoBody("var i = 0; do { i++; } while (i < 5); i = 0; do { i++; } while (i < 5); document.body.textContent = i;")
        )
    }

    @Test
    fun repeatedDoWhileLoopSupportsCompiledCompoundUpdate() {
        assertEquals(
            "6.0",
            executeIntoBody("var total = 0; do { total += 2; } while (total < 6); total = 0; do { total += 2; } while (total < 6); document.body.textContent = total;")
        )
    }

    @Test
    fun repeatedSimpleForLoopTiersUpWithCompiledConditionAndUpdate() {
        assertEquals(
            "6.0",
            executeIntoBody("var total = 0; for (var i = 0; i < 4; i++) { total += i; } total = 0; for (var i = 0; i < 4; i++) { total += i; } document.body.textContent = total;")
        )
    }

    @Test
    fun repeatedWhileLoopSupportsCompiledCompoundUpdate() {
        assertEquals(
            "10.0",
            executeIntoBody("var total = 0; while (total < 10) { total += 2; } total = 0; while (total < 10) { total += 2; } document.body.textContent = total;")
        )
    }

    @Test
    fun repeatedWhileLoopTiersUpWithDecrementUpdate() {
        assertEquals(
            "0.0",
            executeIntoBody("var i = 6; while (i > 0) { i--; } i = 6; while (i > 0) { i--; } document.body.textContent = i;")
        )
    }

    @Test
    fun repeatedDoWhileLoopTiersUpWithSubtractionUpdate() {
        assertEquals(
            "0.0",
            executeIntoBody("var total = 6; do { total -= 2; } while (total > 0); total = 6; do { total -= 2; } while (total > 0); document.body.textContent = total;")
        )
    }

    @Test
    fun repeatedForLoopTiersUpWithDecrementUpdate() {
        assertEquals(
            "3.0",
            executeIntoBody("var total = 0; for (var i = 3; i > 0; i--) { total++; } total = 0; for (var i = 3; i > 0; i--) { total++; } document.body.textContent = total;")
        )
    }

    @Test
    fun repeatedForLoopTiersUpWithSubtractionUpdate() {
        assertEquals(
            "3.0",
            executeIntoBody("var total = 0; for (var i = 6; i > 0; i -= 2) { total++; } total = 0; for (var i = 6; i > 0; i -= 2) { total++; } document.body.textContent = total;")
        )
    }

    @Test
    fun repeatedForLoopCompilesMultipleAssignmentStatements() {
        assertEquals(
            "6.0:8.0",
            executeIntoBody("var total = 0; var product = 1; for (var i = 1; i <= 3; i++) { total += i; product *= 2; } total = 0; product = 1; for (var i = 1; i <= 3; i++) { total += i; product *= 2; } document.body.textContent = total + ':' + product;")
        )
    }

    @Test
    fun repeatedForLoopCompilesCompoundAssignmentBody() {
        assertEquals(
            "12.0",
            executeIntoBody("var total = 0; for (var i = 1; i <= 3; i++) { total += i * 2; } total = 0; for (var i = 1; i <= 3; i++) { total += i * 2; } document.body.textContent = total;")
        )
    }

    @Test
    fun repeatedForLoopCompiledBodyPreservesTaggedStringAddition() {
        assertEquals(
            "xxx",
            executeIntoBody("var output = ''; for (var i = 0; i < 3; i++) { output += 'x'; } output = ''; for (var i = 0; i < 3; i++) { output += 'x'; } document.body.textContent = output;")
        )
    }

    @Test
    fun repeatedForLoopCompilesBothIfElseBranches() {
        assertEquals(
            "15.0:6.0",
            executeIntoBody("var total = 0; var count = 0; for (var i = 0; i < 6; i++) { if (i % 2 === 0) { total += i; } else { total += 3; } count++; } total = 0; count = 0; for (var i = 0; i < 6; i++) { if (i % 2 === 0) { total += i; } else { total += 3; } count++; } document.body.textContent = total + ':' + count;")
        )
    }

    @Test
    fun repeatedForLoopCompilesMultipleStatementsInIfElseBranches() {
        assertEquals(
            "21.0:9.0",
            executeIntoBody("var total = 0; var count = 0; for (var i = 0; i < 6; i++) { if (i % 2 === 0) { total += i; count++; } else { total += 5; count += 2; } } total = 0; count = 0; for (var i = 0; i < 6; i++) { if (i % 2 === 0) { total += i; count++; } else { total += 5; count += 2; } } document.body.textContent = total + ':' + count;")
        )
    }


    @Test
    fun repeatedForLoopCompilesNestedIfElseWithJumpBytecode() {
        assertEquals(
            "19.0:6.0",
            executeIntoBody("var total = 0; for (var i = 0; i < 6; i++) { if (i % 2 === 0) { if (i < 3) { total += 2; } else { total += 6; } } else { total += 3; } } total = 0; for (var i = 0; i < 6; i++) { if (i % 2 === 0) { if (i < 3) { total += 2; } else { total += 6; } } else { total += 3; } } document.body.textContent = total + ':' + 6;")
        )
    }


    @Test
    fun repeatedForLoopCompilesBreakInConditionalBranch() {
        assertEquals(
            "6.0",
            executeIntoBody("var total = 0; for (var i = 0; i < 8; i++) { if (i === 4) { break; } total += i; } total = 0; for (var i = 0; i < 8; i++) { if (i === 4) { break; } total += i; } document.body.textContent = total;")
        )
    }

    @Test
    fun repeatedForLoopCompilesContinueAndRunsForUpdate() {
        assertEquals(
            "9.0",
            executeIntoBody("var total = 0; for (var i = 0; i < 6; i++) { if (i % 2 === 0) { continue; } total += i; } total = 0; for (var i = 0; i < 6; i++) { if (i % 2 === 0) { continue; } total += i; } document.body.textContent = total;")
        )
    }

    @Test
    fun repeatedWhileLoopContinueReturnsToCondition() {
        assertEquals(
            "9.0",
            executeIntoBody("var i = 0; var total = 0; while (i < 6) { i++; if (i % 2 === 0) { continue; } total += i; } i = 0; total = 0; while (i < 6) { i++; if (i % 2 === 0) { continue; } total += i; } document.body.textContent = total;")
        )
    }

    @Test
    fun hotNumericExpressionFallsBackWhenVariableChangesType() {
        assertEquals("4.0", executeIntoBody("var x = 0; while (x < 4) { x++; if (x === 2) x = '2'; } document.body.textContent = x;"))
    }

    @Test
    fun repeatedForLoopCompilesConditionalBodyOperations() {
        assertEquals(
            "6.0:6.0",
            executeIntoBody("var total = 0; var count = 0; for (var i = 0; i < 6; i++) { if (i % 2 === 0) { total += i; } count++; } total = 0; count = 0; for (var i = 0; i < 6; i++) { if (i % 2 === 0) { total += i; } count++; } document.body.textContent = total + ':' + count;")
        )
    }


    @Test
    fun repeatedForLoopOptimizesNestedConditionalJumpChains() {
        assertEquals(
            "29.0",
            executeIntoBody("var total = 0; for (var i = 0; i < 10; i++) { if (i < 3) { if (i === 1) { total += 10; } else { total += 1; } } else { if (i < 7) { total += 2; } else { total += 3; } } } total = 0; for (var i = 0; i < 10; i++) { if (i < 3) { if (i === 1) { total += 10; } else { total += 1; } } else { if (i < 7) { total += 2; } else { total += 3; } } } document.body.textContent = total;")
        )
    }


    @Test
    fun repeatedForLoopCompilesNestedWhileLoopBytecode() {
        assertEquals(
            "6.0",
            executeIntoBody("var total = 0; var j = 0; for (var i = 0; i < 3; i++) { j = 0; while (j < 2) { total += i; j++; } } total = 0; for (var i = 0; i < 3; i++) { j = 0; while (j < 2) { total += i; j++; } } document.body.textContent = total;")
        )
    }

    @Test
    fun nestedLoopBreakDoesNotExitOuterCompiledLoop() {
        assertEquals(
            "3.0",
            executeIntoBody("var total = 0; var j = 0; for (var i = 0; i < 3; i++) { j = 0; while (j < 3) { if (j === 1) { break; } total += i; j++; } } total = 0; for (var i = 0; i < 3; i++) { j = 0; while (j < 3) { if (j === 1) { break; } total += i; j++; } } document.body.textContent = total;")
        )
    }

    @Test
    fun repeatedForLoopCompilesNestedForLoopBytecode() {
        assertEquals(
            "9.0",
            executeIntoBody("var total = 0; for (var i = 0; i < 3; i++) { for (var j = 0; j < 2; j++) { total += i + j; } } total = 0; for (var i = 0; i < 3; i++) { for (var j = 0; j < 2; j++) { total += i + j; } } document.body.textContent = total;")
        )
    }

    @Test
    fun nestedForLoopContinueAndBreakStayInsideInnerLoop() {
        assertEquals(
            "6.0",
            executeIntoBody("var total = 0; for (var i = 0; i < 3; i++) { for (var j = 0; j < 4; j++) { if (j === 1) { continue; } if (j === 3) { break; } total += i; } } total = 0; for (var i = 0; i < 3; i++) { for (var j = 0; j < 4; j++) { if (j === 1) { continue; } if (j === 3) { break; } total += i; } } document.body.textContent = total;")
        )
    }


    @Test
    fun repeatedForLoopCompilesNestedDoWhileLoopBytecode() {
        assertEquals(
            "6.0",
            executeIntoBody("var total = 0; var j = 0; for (var i = 0; i < 3; i++) { j = 0; do { total += i; j++; } while (j < 2); } total = 0; for (var i = 0; i < 3; i++) { j = 0; do { total += i; j++; } while (j < 2); } document.body.textContent = total;")
        )
    }

    @Test
    fun nestedDoWhileBreakDoesNotExitOuterCompiledLoop() {
        assertEquals(
            "3.0",
            executeIntoBody("var total = 0; var j = 0; for (var i = 0; i < 3; i++) { j = 0; do { if (j === 1) { break; } total += i; j++; } while (j < 3); } total = 0; for (var i = 0; i < 3; i++) { j = 0; do { if (j === 1) { break; } total += i; j++; } while (j < 3); } document.body.textContent = total;")
        )
    }


    @Test
    fun hotFunctionCompilesUpToEightElseIfReturnArms() {
        assertEquals(
            "negative:zero:small:medium:large",
            executeIntoBody("function classify(x) { if (x < 0) return 'negative'; else if (x === 0) return 'zero'; else if (x < 3) return 'small'; else if (x < 6) return 'medium'; else return 'large'; } classify(1); classify(2); classify(3); document.body.textContent = classify(-1) + ':' + classify(0) + ':' + classify(2) + ':' + classify(4) + ':' + classify(8);")
        )
    }

    @Test
    fun callSiteInlineCacheGuardsChangingFunctionTargets() {
        assertEquals(
            "19.0",
            executeIntoBody("function add(x) { return x + 1; } function multiply(x) { return x * 2; } let fn = add; let result = 0; for (let i = 1; i <= 4; i++) { if (i === 3) fn = multiply; result += fn(i); } document.body.textContent = String(result);")
        )
    }

    @Test
    fun hotParameterOnlyFunctionCanInlineAtGuardedCallSite() {
        assertEquals(
            "385.0",
            executeIntoBody("function square(x) { return x * x; } let total = 0; total += square(1); total += square(2); total += square(3); total += square(4); total += square(5); total += square(6); total += square(7); total += square(8); total += square(9); total += square(10); document.body.textContent = String(total);")
        )
    }

    @Test
    fun hotBranchFunctionInlinesAtStableCallSiteAndGuardsReturnTypes() {
        assertEquals(
            "large:large:small",
            executeIntoBody("function classify(x) { if (x < 3) return 'small'; else return 'large'; } let result = ''; for (let i = 0; i < 6; i++) { result = classify(i); } document.body.textContent = result + ':' + classify(8) + ':' + classify(-1);")
        )
    }

    @Test
    fun propertyInlineCacheGuardsChangingMapReceiversAndReadsLiveValues() {
        assertEquals(
            "7.0",
            executeIntoBody("let first = {x: 1}; let second = {x: 4}; let current = first; let total = 0; for (let i = 1; i <= 4; i++) { current = i === 3 ? second : first; total += current.x; } document.body.textContent = String(total);")
        )
    }

    @Test
    fun hiddenClassShapeTransitionsAfterAddingObjectProperties() {
        assertEquals(
            "9.0",
            executeIntoBody("let item = {x: 1}; let total = 0; for (let i = 2; i <= 4; i++) { item.y = i; total += item.y; } document.body.textContent = String(total);")
        )
    }

    @Test
    fun shapeTrackedObjectsKeepShapeWhenValuesChangeAndInvalidateOnNewKeys() {
        assertEquals(
            "6.0:3.0:4.0",
            executeIntoBody("let item = {x: 1}; let total = 0; for (let i = 1; i <= 3; i++) { item.x = i; total += item.x; } item.y = 4; document.body.textContent = total + ':' + item.x + ':' + item.y;")
        )
    }

    @Test
    fun slotBackedPropertyReadsWorkAcrossObjectsWithSharedShapes() {
        assertEquals(
            "28.0",
            executeIntoBody("let a = {x: 2, y: 3}; let b = {x: 4, y: 5}; let sum = 0; for (let i = 0; i < 4; i++) { let item = i % 2 === 0 ? a : b; sum += item.x + item.y; } document.body.textContent = String(sum);")
        )
    }

    @Test
    fun shapeGuardedPropertyWritesUpdateSharedSlotsAndPreserveShape() {
        assertEquals(
            "29.0:2.0:4.0",
            executeIntoBody("let a = {x: 1, y: 2}; let b = {x: 3, y: 4}; let current = a; for (let i = 0; i < 6; i++) { current = i % 2 === 0 ? a : b; current.x = i + 10; } document.body.textContent = String(a.x + b.x) + ':' + a.y + ':' + b.y;")
        )
    }

}