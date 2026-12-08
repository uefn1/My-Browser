package com.uefn.mybrowser

import org.json.JSONArray
import org.json.JSONObject
import java.util.WeakHashMap
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.pow

/**
 * Lightweight JavaScript subset interpreter implemented directly in this application.
 */
object BrowserScriptEngine {
    private data class Token(val text: String, val kind: Int)
    private object Undefined

    // Ordered JS object map with a structural version. Replacing an existing value
    // leaves the shape intact; adding/removing a key invalidates cached shape metadata.
    private class ShapeTrackedMap<K, V> : LinkedHashMap<K, V>() {
        private val slotKeys = mutableListOf<K>()
        private val slots = mutableListOf<V>()
        private val slotOffsets = HashMap<K, Int>()
        var shapeVersion: Int = 0
            private set

        fun keysInSlotOrder(): List<K> = slotKeys
        fun getSlot(offset: Int): V? = slots.getOrNull(offset)

        fun setSlot(offset: Int, value: V): Boolean {
            if (offset !in slots.indices) return false
            val key = slotKeys[offset]
            super.put(key, value)
            slots[offset] = value
            return true
        }

        override fun get(key: K): V? {
            val offset = slotOffsets[key] ?: return null
            return slots.getOrNull(offset)
        }

        override fun put(key: K, value: V): V? {
            val offset = slotOffsets[key]
            val previous = if (offset != null) slots[offset] else null
            super.put(key, value)
            if (offset == null) {
                slotOffsets[key] = slots.size
                slotKeys += key
                slots += value
                shapeVersion++
            } else {
                slots[offset] = value
            }
            return previous
        }

        override fun putAll(from: Map<out K, V>) {
            from.forEach { (key, value) -> put(key, value) }
        }

        override fun remove(key: K): V? {
            val offset = slotOffsets[key] ?: return null
            val previous = slots[offset]
            super.remove(key)
            slotKeys.removeAt(offset)
            slots.removeAt(offset)
            slotOffsets.clear()
            slotKeys.forEachIndexed { index, slotKey -> slotOffsets[slotKey] = index }
            shapeVersion++
            return previous
        }

        override fun clear() {
            if (isNotEmpty()) {
                super.clear()
                slotKeys.clear()
                slots.clear()
                slotOffsets.clear()
                shapeVersion++
            }
        }
    }

    // Any new lexical binding can invalidate a cached owner by introducing shadowing.
    // Value overwrites do not change this epoch, so hot lexical loads stay on the fast path.
    @Volatile private var environmentStructureVersion: Long = 0L
    private class EnvironmentBindingMap : LinkedHashMap<String, Any?>() {
        override fun put(key: String, value: Any?): Any? {
            if (!containsKey(key)) environmentStructureVersion++
            return super.put(key, value)
        }
    }
    private class Environment(val parent: Environment? = null) {
        val values = EnvironmentBindingMap()
        fun get(name: String): Any? {
            if (values.containsKey(name)) return values[name]
            if (parent != null) return parent.get(name)
            if (name == "undefined") return Undefined
            throw IllegalStateException("ReferenceError: " + name)
        }
        fun set(name: String, value: Any?) {
            if (values.containsKey(name) || parent == null) values[name] = value else parent.set(name, value)
        }
        fun findOwner(name: String): Environment? {
            if (values.containsKey(name)) return this
            return parent?.findOwner(name)
        }
        fun isVisibleOwner(name: String, owner: Environment): Boolean {
            var current: Environment? = this
            while (current != null) {
                if (current === owner) return current.values.containsKey(name)
                if (current.values.containsKey(name)) return false
                current = current.parent
            }
            return false
        }
    }
    private class FunctionSpecialization {
        var calls: Int = 0
        var observedReturnType: String? = null
        var returnTypeChanged: Boolean = false
        var compilationAttempted: Boolean = false
        var expression: String? = null
        var program: NumericProgram? = null
        var branchProgram: BranchProgram? = null
    }
    private data class BranchArm(
        val condition: NumericProgram,
        val result: NumericProgram,
        var observedReturnType: String? = null
    )
    private data class BranchProgram(
        val arms: List<BranchArm>,
        val fallback: NumericProgram,
        var fallbackObservedReturnType: String? = null
    )
    // Compact control-flow bytecode for hot loops. Jump targets are instruction indices.
    private data class ControlFlowInstruction(val opcode: Int, val target: Int = -1)
    private data class ControlFlowProgram(val instructions: List<ControlFlowInstruction>)
    private data class LoopProgram(
        val condition: NumericProgram,
        val variable: String,
        val update: NumericProgram?,
        val step: Double,
        val updateOperator: String?,
        val body: LoopBodyProgram? = null,
        val controlFlow: ControlFlowProgram
    )
    // Loop-body bytecode: 0=assignment, 1=jump-if-false, 2=unconditional jump.
    private data class LoopBodyOperation(
        val variable: String = "",
        val expression: NumericProgram? = null,
        val step: Double = 0.0,
        val operator: String? = null,
        val opcode: Int = 0,
        val condition: NumericProgram? = null,
        var target: Int = -1,
        val nestedLoop: LoopProgram? = null,
        val sourceExpression: String? = null
    )
    private data class LoopBodyProgram(val operations: List<LoopBodyOperation>)
    private const val MAX_COMPILED_LOOP_BODY_OPERATIONS = 32
    private data class LoopUpdateSource(
        val variable: String,
        val expression: String?,
        val step: Double,
        val operator: String?
    )
    private fun parseLoopUpdate(source: String): LoopUpdateSource? {
        val text = source.trim().removePrefix("{").removeSuffix("}").trim().removeSuffix(";").trim()
        val increment = Regex("""^([A-Za-z_$][\w$]*)\s*(\+\+|--)$""").matchEntire(text)
        if (increment != null) return LoopUpdateSource(increment.groupValues[1], null, if (increment.groupValues[2] == "++") 1.0 else -1.0, null)
        val compound = Regex("""^([A-Za-z_$][\w$]*)\s*(\+=|-=)\s*(.+)$""").matchEntire(text)
            ?: return null
        return LoopUpdateSource(compound.groupValues[1], compound.groupValues[3], 0.0,
            if (compound.groupValues[2] == "+=") "+" else "-")
    }
    private fun splitLoopStatements(source: String): List<String>? {
        val statements = mutableListOf<String>()
        var start = 0
        var parentheses = 0
        var braces = 0
        var brackets = 0
        var quote: Char? = null
        var escaped = false
        for (index in source.indices) {
            val ch = source[index]
            if (quote != null) {
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == quote) quote = null
                continue
            }
            if (ch == '\'' || ch == '"' || ch == '`') { quote = ch; continue }
            when (ch) {
                '(' -> parentheses++
                ')' -> parentheses--
                '{' -> braces++
                '}' -> braces--
                '[' -> brackets++
                ']' -> brackets--
                ';' -> if (parentheses == 0 && braces == 0 && brackets == 0) {
                    source.substring(start, index).trim().takeIf { it.isNotEmpty() }?.let(statements::add)
                    start = index + 1
                }
            }
            if (parentheses < 0 || braces < 0 || brackets < 0) return null
        }
        if (parentheses != 0 || braces != 0 || brackets != 0 || quote != null) return null
        source.substring(start).trim().takeIf { it.isNotEmpty() }?.let(statements::add)
        return statements
    }
    private fun compileLoopOperation(statementSource: String): LoopBodyOperation? {
        val statement = statementSource.trim().removeSuffix(";").trim()
        val update = parseLoopUpdate(statement)
        if (update != null) {
            val expression = update.expression?.let { compileNumericExpression(it) }
            if (update.expression != null && expression == null) return null
            return LoopBodyOperation(update.variable, expression, update.step, update.operator)
        }
        val assignment = Regex("""^([A-Za-z_$][\w$]*)\s*(=|\+=|-=|\*=|/=|%=)\s*(.+)$""")
            .matchEntire(statement) ?: return null
        val rightHandSide = assignment.groupValues[3]
        if (rightHandSide.contains('"') || rightHandSide.contains("'") || rightHandSide.contains('`')) return null
        val expression = compileNumericExpression(rightHandSide)
        val isDirectCall = Regex("""^[A-Za-z_$][\w$]*\s*\(""").containsMatchIn(rightHandSide)
        if (expression == null && !isDirectCall) return null
        val operator = when (assignment.groupValues[2]) {
            "=" -> "="; "+=" -> "+"; "-=" -> "-"; "*=" -> "*"; "/=" -> "/"; else -> "%"
        }
        return if (expression != null) {
            LoopBodyOperation(assignment.groupValues[1], expression, 0.0, operator)
        } else {
            LoopBodyOperation(
                variable = assignment.groupValues[1],
                operator = operator,
                opcode = 9,
                sourceExpression = rightHandSide
            )
        }
    }
    private fun compileLoopBody(source: String): LoopBodyProgram? {
        val text = source.trim().removePrefix("{").removeSuffix("}").trim()
        if (text.isEmpty()) return null
        val statements = splitLoopStatements(text) ?: return null
        val operations = mutableListOf<LoopBodyOperation>()

        fun compileStatements(items: List<String>): Boolean {
            for (statement in items) {
                val conditional = Regex("""^if\s*\((.*?)\)\s*\{([\s\S]*?)\}\s*else\s*\{([\s\S]*)\}$""")
                    .matchEntire(statement)
                if (conditional != null) {
                    val condition = compileNumericExpression(conditional.groupValues[1]) ?: return false
                    val yes = splitLoopStatements(conditional.groupValues[2]) ?: return false
                    val no = splitLoopStatements(conditional.groupValues[3]) ?: return false
                    if (yes.isEmpty() || no.isEmpty()) return false
                    val branch = operations.size
                    operations += LoopBodyOperation(opcode = 1, condition = condition)
                    if (!compileStatements(yes)) return false
                    val jump = operations.size
                    operations += LoopBodyOperation(opcode = 2)
                    operations[branch].target = operations.size
                    if (!compileStatements(no)) return false
                    operations[jump].target = operations.size
                    continue
                }
                val singleBranch = Regex("""^if\s*\((.*?)\)\s*\{([\s\S]*)\}$""")
                    .matchEntire(statement)
                if (singleBranch != null) {
                    val condition = compileNumericExpression(singleBranch.groupValues[1]) ?: return false
                    val nested = splitLoopStatements(singleBranch.groupValues[2]) ?: return false
                    if (nested.isEmpty()) return false
                    val branch = operations.size
                    operations += LoopBodyOperation(opcode = 1, condition = condition)
                    if (!compileStatements(nested)) return false
                    operations[branch].target = operations.size
                    continue
                }
                when (statement.trim()) {
                    "break" -> operations += LoopBodyOperation(opcode = 3)
                    "continue" -> operations += LoopBodyOperation(opcode = 4)
                    else -> {
                        val nestedWhile = Regex("""^while\s*\((.*)\)\s*\{([\s\S]*)\}$""").matchEntire(statement)
                        val nestedFor = Regex("""^for\s*\(([\s\S]*)\)\s*\{([\s\S]*)\}$""").matchEntire(statement)
                        val nestedDoWhile = Regex("""^do\s*\{([\s\S]*)\}\s*while\s*\((.*)\)$""").matchEntire(statement)
                        when {
                            nestedDoWhile != null -> {
                                val nestedProgram = compileLoopProgram(
                                    nestedDoWhile.groupValues[2],
                                    LoopUpdateSource("", null, 0.0, null),
                                    nestedDoWhile.groupValues[1],
                                    mode = 1
                                ) ?: return false
                                operations += LoopBodyOperation(opcode = 8, nestedLoop = nestedProgram)
                            }
                            nestedFor != null -> {
                                val header = splitLoopStatements(nestedFor.groupValues[1]) ?: return false
                                if (header.size != 3) return false
                                val init = Regex("""^(?:(?:var|let|const)\s+)?([A-Za-z_$][\w$]*)\s*=\s*(.+)$""").matchEntire(header[0]) ?: return false
                                val initExpression = compileNumericExpression(init.groupValues[2]) ?: return false
                                val condition = compileNumericExpression(header[1]) ?: return false
                                val update = parseLoopUpdate(header[2]) ?: return false
                                if (update.variable != init.groupValues[1]) return false
                                val nestedProgram = compileLoopProgram(header[1], update, nestedFor.groupValues[2], mode = 2) ?: return false
                                operations += LoopBodyOperation(variable = init.groupValues[1], expression = initExpression, opcode = 6)
                                operations += LoopBodyOperation(opcode = 7, nestedLoop = nestedProgram)
                            }
                            nestedWhile != null -> {
                                val nestedProgram = compileLoopProgram(nestedWhile.groupValues[1], LoopUpdateSource("", null, 0.0, null), nestedWhile.groupValues[2], mode = 0) ?: return false
                                operations += LoopBodyOperation(opcode = 5, nestedLoop = nestedProgram)
                            }
                            else -> operations += compileLoopOperation(statement) ?: return false
                        }
                    }
                }
                if (operations.size > MAX_COMPILED_LOOP_BODY_OPERATIONS) return false
            }
            return operations.size <= MAX_COMPILED_LOOP_BODY_OPERATIONS
        }

        if (!compileStatements(statements) || operations.isEmpty()) return null
        return optimizeLoopBody(operations)
    }

    // Resolve chains of unconditional jumps before execution. The compiler only
    // emits forward branches, but the visited set also makes this pass robust
    // if a later lowering stage introduces a cycle.
    private fun optimizeLoopBody(operations: MutableList<LoopBodyOperation>): LoopBodyProgram? {
        fun resolveTarget(initialTarget: Int): Int {
            var target = initialTarget
            val visited = mutableSetOf<Int>()
            while (target in operations.indices && operations[target].opcode == 2) {
                if (!visited.add(target)) return target
                target = operations[target].target
            }
            return target
        }

        for (operation in operations) {
            if (operation.opcode == 1 || operation.opcode == 2) {
                operation.target = resolveTarget(operation.target)
                if (operation.target !in 0..operations.size) return null
            } else if (operation.opcode !in 0..9) {
                return null
            }
        }
        return LoopBodyProgram(operations.toList())
    }

    // mode: 0=while, 1=do-while, 2=for. The compiler patches explicit
    // conditional and unconditional jump targets into a small basic-block graph.
    private fun compileLoopProgram(
        conditionSource: String,
        update: LoopUpdateSource,
        bodySource: String? = null,
        mode: Int = 0
    ): LoopProgram? {
        val condition = compileNumericExpression(conditionSource) ?: return null
        val expression = update.expression?.let { compileNumericExpression(it) }
        if (update.expression != null && expression == null) return null
        val body = bodySource?.let { compileLoopBody(it) }
        if (bodySource != null && body == null) return null
        val instructions = when (mode) {
            1 -> listOf(
                ControlFlowInstruction(1),                 // body
                ControlFlowInstruction(0, 3),               // test; exit when false
                ControlFlowInstruction(2, 0)                // back edge
            )
            2 -> listOf(
                ControlFlowInstruction(0, 4),               // test; exit when false
                ControlFlowInstruction(1),                   // body
                ControlFlowInstruction(3),                   // for-update
                ControlFlowInstruction(2, 0)                 // back edge
            )
            else -> listOf(
                ControlFlowInstruction(0, 3),               // test; exit when false
                ControlFlowInstruction(1),                   // body
                ControlFlowInstruction(2, 0)                 // back edge
            )
        }
        return LoopProgram(condition, update.variable, expression, update.step, update.operator, body,
            ControlFlowProgram(instructions))
    }
    // Returns 0 for normal completion, 1 for break, and 2 for continue.
    private fun executeLoopBody(body: LoopBodyProgram, environment: Environment): Int {
        var pc = 0
        var steps = 0
        while (pc in body.operations.indices) {
            check(++steps <= MAX_COMPILED_LOOP_BODY_OPERATIONS * 10_000) { "Loop body bytecode limit exceeded" }
            val operation = body.operations[pc]
            when (operation.opcode) {
                0 -> {
                    val current = environment.get(operation.variable)
                    val next = when {
                        operation.expression == null -> number(current) + operation.step
                        operation.operator == "=" -> executeNumericProgram(operation.expression, environment)
                        else -> binary(current, operation.operator!!, executeNumericProgram(operation.expression, environment))
                    }
                    environment.set(operation.variable, next)
                    pc++
                }
                1 -> if (!truthy(executeNumericProgram(operation.condition!!, environment))) pc = operation.target else pc++
                2 -> pc = operation.target
                3 -> return 1
                4 -> return 2
                5, 7, 8 -> {
                    executeControlFlowProgram(operation.nestedLoop ?: error("Missing nested loop program"), environment)
                    pc++
                }
                6 -> {
                    environment.set(operation.variable, executeNumericProgram(operation.expression ?: error("Missing for initializer"), environment))
                    pc++
                }
                9 -> {
                    val value = Parser(compile(operation.sourceExpression ?: error("Missing call expression")).tokens, environment)
                        .evaluateExpressionForBytecode()
                    val next = if (operation.operator == "=") value
                        else binary(environment.get(operation.variable), operation.operator!!, value)
                    environment.set(operation.variable, next)
                    pc++
                }
                else -> error("Invalid loop-body opcode: " + operation.opcode)
            }
        }
        return 0
    }
    private fun applyLoopUpdate(program: LoopProgram, environment: Environment) {
        val current = environment.get(program.variable)
        val next = if (program.updateOperator == null) number(current) + program.step
            else binary(current, program.updateOperator, executeNumericProgram(program.update!!, environment))
        environment.set(program.variable, next)
    }

    // Execute control-flow bytecode by program counter. Opcode 0 tests the loop
    // condition, 1 executes the body, 2 jumps, and 3 applies a for-loop update.
    private fun executeControlFlowProgram(program: LoopProgram, environment: Environment) {
        var pc = 0
        var iterations = 0
        while (pc in program.controlFlow.instructions.indices) {
            val instruction = program.controlFlow.instructions[pc]
            when (instruction.opcode) {
                0 -> {
                    if (!truthy(executeNumericProgram(program.condition, environment))) pc = instruction.target
                    else pc++
                }
                1 -> {
                    val body = program.body
                    if (body != null) {
                        when (executeLoopBody(body, environment)) {
                            1 -> pc = program.controlFlow.instructions.size
                            else -> pc++
                        }
                    } else {
                        applyLoopUpdate(program, environment)
                        pc++
                    }
                }
                2 -> {
                    check(++iterations <= 10_000) { "Loop limit exceeded" }
                    pc = instruction.target
                }
                3 -> {
                    applyLoopUpdate(program, environment)
                    pc++
                }
                else -> error("Invalid control-flow opcode: " + instruction.opcode)
            }
        }
    }
    private data class HotLoopEntry(var hits: Int = 0, var attempted: Boolean = false, var program: LoopProgram? = null)
    private val hotLoops = object : LinkedHashMap<String, HotLoopEntry>(16, 0.75f, true) {}
    private const val MAX_HOT_LOOPS = 128
    private data class CallSiteEntry(
        val function: FunctionValue,
        val argumentSignature: String,
        var inlineHits: Int = 0
    )
    private class CallSiteInlineCache {
        val entries = mutableListOf<CallSiteEntry>()
        var megamorphic = false
    }
    private class FunctionValue(val parameters: List<String>, val body: String, val closure: Environment) {
        // A small polymorphic inline cache: each argument-type signature owns
        // independent feedback and bytecode, preventing one signature poisoning another.
        val specializations = object : LinkedHashMap<String, FunctionSpecialization>(8, 0.75f, true) {}
    }
    private class NativeFunction(val invoke: (List<Any?>) -> Any?)
    private class DocumentValue(val document: BrowserDocument)
    private class WindowValue(val document: BrowserDocument)
    private class StyleValue(val element: DomElement)
    private class ClassListValue(val element: DomElement)
    private class Reference(val name: String)
    private class PropertyReference(val target: Any?, val name: String, val site: Int)
    // Hidden-class metadata: objects with the same ordered property layout share a shape.
    private data class HiddenClassShape(val id: Int, val keys: List<String>, val offsets: Map<String, Int>)
    private data class PropertyCacheEntry(val shapeId: Int, val name: String, val offset: Int)
    private class PropertyInlineCache {
        val entries = mutableListOf<PropertyCacheEntry>()
        var megamorphic = false
    }
    private class ReturnSignal(val result: Any?) : RuntimeException()
    private class BreakSignal : RuntimeException()
    private class ContinueSignal : RuntimeException()
    private class EventValue(val type: String, val target: DomElement) {
        var currentTarget: DomElement = target
        var defaultPrevented = false
        var propagationStopped = false
    }

    private val environments = WeakHashMap<BrowserDocument, Environment>()
    private val listeners = WeakHashMap<DomElement, MutableMap<String, MutableList<Any?>>>()

    // Reusable compiler front-end output. This is a tokenized intermediate
    // representation, not native machine code or a V8-compatible JIT.
    private data class CompiledScript(val tokens: List<Token>, var executions: Int = 0)
    private val compiledScripts = object : LinkedHashMap<String, CompiledScript>(32, 0.75f, true) {}
    private var compiledSourceChars = 0
    private const val MAX_COMPILED_SCRIPTS = 128
    private const val MAX_COMPILED_SOURCE_CHARS = 4 * 1024 * 1024
    private const val MAX_CACHEABLE_SCRIPT_CHARS = 256 * 1024

    // Tagged-value bytecode tier for hot side-effect-free expressions.
    // Unsupported syntax falls back to the interpreter.
    private data class NumericIrInstruction(
        val opcode: Int,
        val operand: Double = 0.0,
        val name: String = "",
        val value: Any? = null
    )
    private data class NumericInstruction(
        val opcode: Int,
        val operand: Double = 0.0,
        val name: String = "",
        val value: Any? = null,
        var cachedEnvironment: Environment? = null,
        var cachedEnvironmentVersion: Long = -1L,
        // Bit 0: observed Number/Number; bit 1: observed a tagged non-Number pair.
        // Seeing a non-number never disables the guarded Number path permanently.
        @Volatile var numericTypeFeedback: Int = 0,
        @Volatile var numericTypeMisses: Int = 0
    )
    private fun optimizeNumericIr(ir: MutableList<NumericIrInstruction>) {
        // Reuse the conservative constant-folding rules at the IR level, before VM lowering.
        val working = ir.mapTo(mutableListOf()) { NumericInstruction(it.opcode, it.operand, it.name, it.value) }
        optimizeNumericInstructions(working)
        ir.clear()
        working.forEach { ir += NumericIrInstruction(it.opcode, it.operand, it.name, it.value) }
    }

    private fun lowerNumericIr(ir: List<NumericIrInstruction>): MutableList<NumericInstruction> =
        ir.mapTo(mutableListOf()) { NumericInstruction(it.opcode, it.operand, it.name, it.value) }

    private data class NativeNumericPlan(
        val opcodes: IntArray,
        val operands: IntArray,
        val constants: DoubleArray,
        val maxArgumentIndex: Int,
        val resultIsBoolean: Boolean,
        val maxStackDepth: Int
    )
    private object BrowserNativeJit {
        val available: Boolean = try {
            System.loadLibrary("browserjit")
            true
        } catch (_: LinkageError) {
            false
        }

        @JvmStatic private external fun nativeRun(
            opcodes: IntArray,
            operands: IntArray,
            constants: DoubleArray,
            arguments: DoubleArray,
            maxStackDepth: Int
        ): Double

        fun execute(plan: NativeNumericPlan, arguments: DoubleArray): Any? {
            if (!available) return null
            return try {
                val result = nativeRun(plan.opcodes, plan.operands, plan.constants, arguments, plan.maxStackDepth)
                if (plan.resultIsBoolean) result != 0.0 else result
            } catch (_: LinkageError) {
                null
            }
        }
    }
    private data class NumericProgram(
        val instructions: List<NumericInstruction>,
        val maxStackDepth: Int,
        @Volatile var nativePlan: NativeNumericPlan? = null,
        @Volatile var nativePlanAttempted: Boolean = false
    )
    // Bytecode never invokes user code, so each thread can reuse its tagged-value stack.
    private val numericExecutionStack = object : ThreadLocal<Array<Any?>>() {
        override fun initialValue(): Array<Any?> = arrayOfNulls(16)
    }
    private data class HotNumericEntry(var hits: Int = 0, var attempted: Boolean = false, var program: NumericProgram? = null)
    private val hotNumericExpressions = object : LinkedHashMap<String, HotNumericEntry>(32, 0.75f, true) {}
    private const val NUMERIC_HOT_THRESHOLD = 3
    private const val FUNCTION_HOT_THRESHOLD = 3
    private const val MAX_HOT_NUMERIC_EXPRESSIONS = 256

    // 0=numeric constant, 1=negate, 2..7=arithmetic, 8=unary plus, 9=load variable,
    // 10..17=comparisons, 18=logical not, 19=logical and, 20=logical or,
    // 21=argument load, 22=tagged constant.
    private fun compileNumericExpression(source: String, parameterNames: List<String> = emptyList()): NumericProgram? {
        val tokens = Lexer(source).scan().dropLast(1)
        if (tokens.isEmpty()) return null
        val ir = mutableListOf<NumericIrInstruction>()
        val operators = mutableListOf<String>()
        val precedence = mapOf(
            // Exponentiation binds more tightly than a leading unary sign in JavaScript:
            // -2 ** 2 is parsed as -(2 ** 2), while 2 ** -2 is valid.
            "**" to 5, "u+" to 4, "u-" to 4, "u!" to 4,
            "*" to 3, "/" to 3, "%" to 3,
            "+" to 2, "-" to 2,
            ">" to 1, "<" to 1, ">=" to 1, "<=" to 1,
            "==" to 0, "===" to 0, "!=" to 0, "!==" to 0,
            "&&" to -1,
            "||" to -2
        )
        var expectOperand = true
        for (token in tokens) {
            if (token.kind == 1 || token.kind == 0 || token.kind == 2) {
                if (!expectOperand) return null
                when {
                    token.kind == 1 -> {
                        val value = token.text.toDoubleOrNull() ?: return null
                        ir += NumericIrInstruction(0, value)
                    }
                    token.kind == 2 -> ir += NumericIrInstruction(22, value = token.text)
                    token.text == "true" -> ir += NumericIrInstruction(22, value = true)
                    token.text == "false" -> ir += NumericIrInstruction(22, value = false)
                    token.text == "null" -> ir += NumericIrInstruction(22, value = null)
                    token.text == "undefined" -> ir += NumericIrInstruction(22, value = Undefined)
                    token.text == "NaN" -> ir += NumericIrInstruction(0, Double.NaN)
                    token.text == "Infinity" -> ir += NumericIrInstruction(0, Double.POSITIVE_INFINITY)
                    token.text == "this" -> return null
                    else -> {
                        val parameterIndex = parameterNames.indexOf(token.text)
                        if (parameterIndex >= 0) ir += NumericIrInstruction(21, parameterIndex.toDouble())
                        else ir += NumericIrInstruction(9, name = token.text)
                    }
                }
                expectOperand = false
                continue
            }
            val op = token.text
            if (op == "(") {
                if (!expectOperand) return null
                operators += op
            } else if (op == ")") {
                if (expectOperand) return null
                while (operators.isNotEmpty() && operators.last() != "(") emitNumericOperator(operators.removeAt(operators.lastIndex), ir)
                if (operators.isEmpty()) return null
                operators.removeAt(operators.lastIndex)
                expectOperand = false
            } else {
                val normalized = if (expectOperand && op in setOf("+", "-", "!")) "u$op" else op
                if (normalized !in precedence) return null
                if (expectOperand && normalized !in setOf("u+", "u-", "u!")) return null
                // A prefix operator belongs to the operand that follows it.
                // Do not pop a pending exponent here: 2 ** -2 must become
                // 2, 2, unary-minus, power (not an invalid early power).
                if (!expectOperand) {
                    while (operators.isNotEmpty() && operators.last() != "(") {
                        val top = operators.last()
                        val topPrec = precedence[top] ?: break
                        val currentPrec = precedence[normalized] ?: break
                        val rightAssociative = normalized == "**" || normalized == "u+"
                            || normalized == "u-" || normalized == "u!"
                        if (topPrec > currentPrec || (topPrec == currentPrec && !rightAssociative)) {
                            emitNumericOperator(operators.removeAt(operators.lastIndex), ir)
                        } else break
                    }
                }
                operators += normalized
                expectOperand = true
            }
        }
        if (expectOperand) return null
        while (operators.isNotEmpty()) {
            val op = operators.removeAt(operators.lastIndex)
            if (op == "(") return null
            emitNumericOperator(op, ir)
        }
        // Optimize the typed postfix IR, then lower it into executable VM instructions.
        optimizeNumericIr(ir)
        val output = lowerNumericIr(ir)
        var stackDepth = 0
        var maxStackDepth = 0
        for (instruction in output) {
            if (instruction.opcode == 0 || instruction.opcode == 9 || instruction.opcode == 21 || instruction.opcode == 22) stackDepth++
            else {
                val needed = if (instruction.opcode == 1 || instruction.opcode == 8 || instruction.opcode == 18) 1 else 2
                if (stackDepth < needed) return null
                stackDepth += 1 - needed
            }
            maxStackDepth = maxOf(maxStackDepth, stackDepth)
        }
        if (stackDepth != 1) return null
        return NumericProgram(output, maxStackDepth.coerceAtLeast(1))
    }

    // Fold only numeric constant arithmetic and preserve boolean result tags.
    // Dynamic lexical loads retain guarded environment-owner caches.
    private fun optimizeNumericInstructions(instructions: MutableList<NumericInstruction>) {
        var changed: Boolean
        do {
            changed = false
            var index = 0
            while (index < instructions.size) {
                val current = instructions[index]
                if (current.opcode in setOf(1, 8, 18) && index >= 1) {
                    val value = instructions[index - 1]
                    if (value.opcode == 0) {
                        val folded = when (current.opcode) {
                            1 -> -value.operand
                            8 -> value.operand
                            else -> if (value.operand == 0.0 || value.operand.isNaN()) 1.0 else 0.0
                        }
                        instructions[index - 1] = if (current.opcode == 18) {
                            NumericInstruction(22, value = folded != 0.0)
                        } else NumericInstruction(0, folded)
                        instructions.removeAt(index)
                        changed = true
                        index = (index - 1).coerceAtLeast(0)
                        continue
                    }
                }
                if (current.opcode in 2..7 || current.opcode in 10..17) {
                    if (index >= 2) {
                        val left = instructions[index - 2]
                        val right = instructions[index - 1]
                        if (left.opcode == 0 && right.opcode == 0) {
                            val a = left.operand
                            val b = right.operand
                            val folded = when (current.opcode) {
                                2 -> a + b
                                3 -> a - b
                                4 -> a * b
                                5 -> a / b
                                6 -> a % b
                                7 -> a.pow(b)
                                10, 11 -> if (a == b) 1.0 else 0.0
                                12, 13 -> if (a != b) 1.0 else 0.0
                                14 -> if (a > b) 1.0 else 0.0
                                15 -> if (a < b) 1.0 else 0.0
                                16 -> if (a >= b) 1.0 else 0.0
                                17 -> if (a <= b) 1.0 else 0.0
                                else -> Double.NaN
                            }
                            instructions[index - 2] = if (current.opcode in 10..17) {
                                NumericInstruction(22, value = folded != 0.0)
                            } else NumericInstruction(0, folded)
                            instructions.removeAt(index - 1)
                            instructions.removeAt(index - 1)
                            changed = true
                            index = (index - 2).coerceAtLeast(0)
                            continue
                        }
                    }
                }
                // Algebraic identities that are exact for IEEE-754 Number values.
                // Do not rewrite x + 0: it can change the sign of negative zero.
                if (current.opcode == 4 || current.opcode == 5 || current.opcode == 7) {
                    if (index >= 2) {
                        val left = instructions[index - 2]
                        val right = instructions[index - 1]
                        val leftIsOne = left.opcode == 0 && left.operand == 1.0
                        val rightIsOne = right.opcode == 0 && right.operand == 1.0
                        val removableLeft = current.opcode == 4 && leftIsOne
                        val removableRight = rightIsOne
                        if (removableLeft || removableRight) {
                            if (removableLeft) {
                                // 1 * x -> x. Move the right expression into the left slot.
                                instructions[index - 2] = right
                                instructions.removeAt(index - 1)
                                instructions.removeAt(index - 1)
                            } else {
                                // x * 1, x / 1 and x ** 1 -> x.
                                instructions.removeAt(index - 1)
                                instructions.removeAt(index - 1)
                            }
                            changed = true
                            index = (index - 2).coerceAtLeast(0)
                            continue
                        }
                    }
                }
                index++
            }
        } while (changed)
    }

    private fun emitNumericOperator(operator: String, output: MutableList<NumericIrInstruction>) {
        val opcode = when (operator) {
            "u-" -> 1
            "u+" -> 8
            "u!" -> 18
            "+" -> 2
            "-" -> 3
            "*" -> 4
            "/" -> 5
            "%" -> 6
            "**" -> 7
            "==" -> 10
            "===" -> 11
            "!=" -> 12
            "!==" -> 13
            ">" -> 14
            "<" -> 15
            ">=" -> 16
            "<=" -> 17
            "&&" -> 19
            "||" -> 20
            else -> return
        }
        output += NumericIrInstruction(opcode)
    }

    private fun prepareNativeNumericPlan(program: NumericProgram): NativeNumericPlan? {
        if (program.instructions.size < 3 || program.maxStackDepth !in 1..256) return null
        val opcodes = IntArray(program.instructions.size)
        val operands = IntArray(program.instructions.size)
        val constants = mutableListOf<Double>()
        var maxArgumentIndex = -1
        var resultIsBoolean = false
        program.instructions.forEachIndexed { index, instruction ->
            when (instruction.opcode) {
                0 -> {
                    if (constants.size > 4095) return null
                    opcodes[index] = 0
                    operands[index] = constants.size
                    constants += instruction.operand
                }
                21 -> {
                    val argumentIndex = instruction.operand.toInt()
                    if (argumentIndex !in 0..4095) return null
                    opcodes[index] = 21
                    operands[index] = argumentIndex
                    maxArgumentIndex = maxOf(maxArgumentIndex, argumentIndex)
                }
                1, 2, 3, 4, 5, 6, 7, 8, 18 -> {
                    // Unary plus is identity; logical not uses a guarded numeric truthiness check.
                    opcodes[index] = instruction.opcode
                    if (instruction.opcode == 1 && index == 0) return null
                }
                19, 20 -> {
                    // Numeric logical operators return one of their operands, not a Boolean.
                    opcodes[index] = instruction.opcode
                }
                10, 11, 12, 13, 14, 15, 16, 17 -> {
                    // In the numeric-only tier, a comparison can feed later arithmetic:
                    // JavaScript converts its Boolean result to 0/1 for numeric operators.
                    opcodes[index] = instruction.opcode
                    if (index == program.instructions.lastIndex) resultIsBoolean = true
                }
                else -> return null
            }
        }
        resultIsBoolean = program.instructions.lastOrNull()?.opcode == 18 ||
            program.instructions.lastOrNull()?.opcode in 10..17
        return NativeNumericPlan(opcodes, operands, constants.toDoubleArray(), maxArgumentIndex, resultIsBoolean, program.maxStackDepth)
    }

    private fun executeNumericProgram(program: NumericProgram, environment: Environment, arguments: List<Any?> = emptyList()): Any? {
        if (BrowserNativeJit.available && !program.nativePlanAttempted) {
            synchronized(program) {
                if (!program.nativePlanAttempted) {
                    program.nativePlan = prepareNativeNumericPlan(program)
                    program.nativePlanAttempted = true
                }
            }
        }
        val nativePlan = program.nativePlan
        if (nativePlan != null && nativePlan.maxArgumentIndex < arguments.size &&
            (0..nativePlan.maxArgumentIndex).all { arguments[it] is Double }) {
            val nativeArguments = DoubleArray(nativePlan.maxArgumentIndex + 1) { arguments[it] as Double }
            BrowserNativeJit.execute(nativePlan, nativeArguments)?.let { return it }
        }
        var stack = numericExecutionStack.get()
        if (stack.size < program.maxStackDepth) {
            stack = arrayOfNulls(program.maxStackDepth.coerceAtLeast(stack.size * 2))
            numericExecutionStack.set(stack)
        }
        var size = 0
        try {
            for (instruction in program.instructions) {
                when (instruction.opcode) {
                    0 -> stack[size++] = instruction.operand
                    22 -> stack[size++] = instruction.value
                    21 -> {
                        // Parameters are read from the current call frame, including non-numeric values.
                        val index = instruction.operand.toInt()
                        stack[size++] = if (index in arguments.indices) arguments[index] else Undefined
                    }
                    9 -> {
                        // A stable structure epoch proves that no intervening scope gained a
                        // shadowing binding. This removes the parent-chain walk from hot loads.
                        val version = environmentStructureVersion
                        var owner = instruction.cachedEnvironment
                        if (owner == null || instruction.cachedEnvironmentVersion != version ||
                            !environment.isVisibleOwner(instruction.name, owner)) {
                            owner = environment.findOwner(instruction.name) ?: return null
                            instruction.cachedEnvironment = owner
                            instruction.cachedEnvironmentVersion = environmentStructureVersion
                        }
                        stack[size++] = owner.values[instruction.name]
                    }
                    8 -> stack[size - 1] = number(stack[size - 1])
                    1 -> stack[size - 1] = -number(stack[size - 1])
                    18 -> stack[size - 1] = !truthy(stack[size - 1])
                    else -> {
                        val right = stack[--size]
                        val left = stack[size - 1]
                        val numericOpcode = instruction.opcode in 2..7 || instruction.opcode in 10..17
                        if (numericOpcode) {
                            if (left is Double && right is Double) {
                                // Guarded Number fast path remains available after a tagged
                                // fallback, so a later Number/Number pair can specialize again.
                                instruction.numericTypeFeedback = instruction.numericTypeFeedback or 1
                                stack[size - 1] = when (instruction.opcode) {
                                    2 -> left + right
                                    3 -> left - right
                                    4 -> left * right
                                    5 -> left / right
                                    6 -> left % right
                                    7 -> left.pow(right)
                                    10, 11 -> left == right
                                    12, 13 -> left != right
                                    14 -> left > right
                                    15 -> left < right
                                    16 -> left >= right
                                    17 -> left <= right
                                    else -> Undefined
                                }
                            } else {
                                // Record polymorphic tagged inputs and execute the full JS
                                // operator. This is a per-execution deopt, not a permanent one.
                                synchronized(instruction) {
                                    instruction.numericTypeFeedback = instruction.numericTypeFeedback or 2
                                    instruction.numericTypeMisses++
                                }
                                stack[size - 1] = genericNumericOperation(instruction.opcode, left, right)
                            }
                        } else {
                            stack[size - 1] = when (instruction.opcode) {
                                19 -> if (truthy(left)) right else left
                                20 -> if (truthy(left)) left else right
                                else -> Undefined
                            }
                        }
                    }
                }
            }
            return stack[0]
        } finally {
            // Do not retain page objects or strings in the reusable thread-local stack.
            for (index in 0 until size) stack[index] = null
        }
    }

    private fun genericNumericOperation(opcode: Int, left: Any?, right: Any?): Any? = when (opcode) {
        2 -> binary(left, "+", right)
        3 -> binary(left, "-", right)
        4 -> binary(left, "*", right)
        5 -> binary(left, "/", right)
        6 -> binary(left, "%", right)
        7 -> binary(left, "**", right)
        10 -> binary(left, "==", right)
        11 -> binary(left, "===", right)
        12 -> binary(left, "!=", right)
        13 -> binary(left, "!==", right)
        14 -> binary(left, ">", right)
        15 -> binary(left, "<", right)
        16 -> binary(left, ">=", right)
        17 -> binary(left, "<=", right)
        else -> Undefined
    }

    // Tier up only side-effect-free while loops with a single local increment/update.
    // All other loop bodies retain the full interpreter path.
    // Tier up only side-effect-free while loops with a single local increment/update.
    // All other loop bodies retain the full interpreter path.
    private fun runHotNumericLoop(conditionSource: String, bodySource: String, environment: Environment): Boolean? {
        val body = bodySource.trim()
        val updateSource = parseLoopUpdate(body) ?: return null
        if (environment.findOwner(updateSource.variable) == null) return null
        val key = conditionSource.trim() + "|" + body
        val entry = hotLoops.getOrPut(key) { HotLoopEntry() }
        entry.hits++
        if (!entry.attempted && entry.hits >= 2) {
            entry.attempted = true
            entry.program = compileLoopProgram(conditionSource, updateSource, mode = 0)
        }
        while (hotLoops.size > MAX_HOT_LOOPS) {
            val iterator = hotLoops.entries.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
        val program = entry.program ?: return null
        executeControlFlowProgram(program, environment)
        return true
    }

    // A do-while tier for a single local increment/update. The body runs before
    // the condition, preserving do-while's mandatory first iteration.
    private fun runHotNumericDoWhileLoop(conditionSource: String, bodySource: String, environment: Environment): Boolean? {
        val updateSource = parseLoopUpdate(bodySource) ?: return null
        if (environment.findOwner(updateSource.variable) == null) return null
        val key = "do|" + conditionSource.trim() + "|" + bodySource.trim()
        val entry = hotLoops.getOrPut(key) { HotLoopEntry() }
        entry.hits++
        if (!entry.attempted && entry.hits >= 2) {
            entry.attempted = true
            entry.program = compileLoopProgram(conditionSource, updateSource, mode = 1)
        }
        while (hotLoops.size > MAX_HOT_LOOPS) {
            val iterator = hotLoops.entries.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
        val program = entry.program ?: return null
        executeControlFlowProgram(program, environment)
        return true
    }

    private fun runHotNumericExpression(source: String, environment: Environment): Any? {
        val entry = hotNumericExpressions.getOrPut(source) { HotNumericEntry() }
        entry.hits++
        if (!entry.attempted && entry.hits >= NUMERIC_HOT_THRESHOLD) {
            entry.attempted = true
            entry.program = compileNumericExpression(source)
        }
        while (hotNumericExpressions.size > MAX_HOT_NUMERIC_EXPRESSIONS) {
            val iterator = hotNumericExpressions.entries.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
        return entry.program?.let { executeNumericProgram(it, environment) }
    }

    private fun compile(source: String): CompiledScript {
        if (source.length > MAX_CACHEABLE_SCRIPT_CHARS) return CompiledScript(Lexer(source).scan())
        val cached = compiledScripts[source]
        if (cached != null) {
            cached.executions++
            return cached
        }
        val result = CompiledScript(Lexer(source).scan(), 1)
        compiledScripts[source] = result
        compiledSourceChars += source.length
        while (compiledScripts.size > MAX_COMPILED_SCRIPTS ||
            compiledSourceChars > MAX_COMPILED_SOURCE_CHARS) {
            val eldest = compiledScripts.entries.iterator()
            if (!eldest.hasNext()) break
            val entry = eldest.next()
            compiledSourceChars -= entry.key.length
            eldest.remove()
        }
        return result
    }
    private val timerExecutor = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "mybrowser-js-timers").apply { isDaemon = true }
    }
    private val nextTimerId = AtomicInteger(1)
    private val timers = ConcurrentHashMap<Int, ScheduledFuture<*>>()

    private fun scheduleTimer(args: List<Any?>, repeating: Boolean): Int {
        val callback = args.firstOrNull()
        if (callback !is FunctionValue && callback !is NativeFunction) return 0
        val delay = number(args.getOrNull(1)).toLong().coerceIn(0L, 60_000L)
        val id = nextTimerId.getAndIncrement()
        val extraArgs = args.drop(2)
        val task = Runnable {
            try {
                synchronized(this) { invokeCallback(callback, extraArgs) }
            } catch (_: Exception) {
                // A page callback must not terminate the shared timer thread.
            } finally {
                if (!repeating) timers.remove(id)
            }
        }
        val future = if (repeating) {
            timerExecutor.scheduleAtFixedRate(task, delay, delay.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        } else {
            timerExecutor.schedule(task, delay, TimeUnit.MILLISECONDS)
        }
        timers[id] = future
        return id
    }

    private fun cancelTimer(value: Any?) {
        val id = number(value).toInt()
        timers.remove(id)?.cancel(false)
    }

    @Synchronized
    fun execute(source: String, document: BrowserDocument) {
        if (source.length > 2_000_000) return
        val env = environments.getOrPut(document) { createEnvironment(document) }
        Parser(compile(source).tokens, env).program()
    }

    @Synchronized
    fun dispatchEvent(document: BrowserDocument, target: DomElement, type: String): Boolean {
        val event = EventValue(type, target)
        val path = mutableListOf<DomElement>()
        var current: DomElement? = target
        while (current != null) { path += current; current = current.parentElement }
        for (node in path) {
            event.currentTarget = node
            listeners[node]?.get(type)?.toList()?.forEach { invokeCallback(it, listOf(event), node) }
            if (event.propagationStopped) break
        }
        val inline = target.getAttribute("on" + type)
        if (!inline.isNullOrBlank()) {
            val env = environments.getOrPut(document) { createEnvironment(document) }
            Parser(compile(inline).tokens, env).program()
        }
        return !event.defaultPrevented
    }
    private fun createEnvironment(document: BrowserDocument): Environment {
        val env = Environment()
        val doc = DocumentValue(document)
        val win = WindowValue(document)
        env.values["document"] = doc
        env.values["window"] = win
        env.values["self"] = win
        env.values["globalThis"] = win
        env.values["console"] = mapOf(
            "log" to NativeFunction { Undefined }, "info" to NativeFunction { Undefined },
            "warn" to NativeFunction { Undefined }, "error" to NativeFunction { Undefined },
            "debug" to NativeFunction { Undefined }
        )
        env.values["Math"] = mapOf(
            "abs" to NativeFunction { kotlin.math.abs(number(it.firstOrNull())) },
            "floor" to NativeFunction { kotlin.math.floor(number(it.firstOrNull())) },
            "ceil" to NativeFunction { kotlin.math.ceil(number(it.firstOrNull())) },
            "round" to NativeFunction { kotlin.math.floor(number(it.firstOrNull()) + 0.5) },
            "trunc" to NativeFunction { number(it.firstOrNull()).toLong().toDouble() },
            "max" to NativeFunction { it.map(::number).maxOrNull() ?: Double.NEGATIVE_INFINITY },
            "min" to NativeFunction { it.map(::number).minOrNull() ?: Double.POSITIVE_INFINITY },
            "pow" to NativeFunction { number(it.getOrNull(0)).pow(number(it.getOrNull(1))) },
            "sqrt" to NativeFunction { kotlin.math.sqrt(number(it.firstOrNull())) },
            "random" to NativeFunction { Math.random() }
        )
        env.values["JSON"] = mapOf(
            "stringify" to NativeFunction { jsonStringify(it.firstOrNull()) },
            "parse" to NativeFunction { jsonParse(string(it.firstOrNull())) }
        )
        env.values["parseInt"] = NativeFunction { args ->
            val raw = string(args.firstOrNull()).trim()
            val radix = (args.getOrNull(1) as? Number)?.toInt() ?: 10
            raw.toLongOrNull(radix.coerceIn(2, 36))?.toDouble() ?: Double.NaN
        }
        env.values["parseFloat"] = NativeFunction { args ->
            val raw = string(args.firstOrNull()).trim()
            Regex("^[+-]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?").find(raw)?.value?.toDoubleOrNull() ?: Double.NaN
        }
        env.values["isNaN"] = NativeFunction { number(it.firstOrNull()).isNaN() }
        env.values["isFinite"] = NativeFunction { number(it.firstOrNull()).isFinite() }
        env.values["Number"] = NativeFunction { number(it.firstOrNull()) }
        env.values["String"] = NativeFunction { string(it.firstOrNull()) }
        env.values["Boolean"] = NativeFunction { truthy(it.firstOrNull()) }
        env.values["Array"] = mapOf(
            "isArray" to NativeFunction { it.firstOrNull() is List<*> },
            "from" to NativeFunction { args ->
                when (val source = args.firstOrNull()) {
                    is List<*> -> source.toList()
                    is String -> source.map { it.toString() }
                    is Map<*, *> -> source.values.toList()
                    else -> emptyList<Any?>()
                }.let { values ->
                    val mapper = args.getOrNull(1)
                    if (mapper == null || mapper === Undefined) values
                    else values.mapIndexed { index, value -> invokeCallback(mapper, listOf(value, index)) }
                }
            },
            "of" to NativeFunction { it.toList() }
        )
        env.values["Object"] = mapOf(
            "keys" to NativeFunction { args ->
                when (val value = args.firstOrNull()) {
                    is Map<*, *> -> value.keys.map(::string)
                    is List<*> -> value.indices.map(Int::toString)
                    is String -> value.indices.map(Int::toString)
                    else -> emptyList<String>()
                }
            },
            "values" to NativeFunction { args ->
                when (val value = args.firstOrNull()) {
                    is Map<*, *> -> value.values.toList()
                    is List<*> -> value.toList()
                    is String -> value.map { it.toString() }
                    else -> emptyList<Any?>()
                }
            },
            "entries" to NativeFunction { args ->
                when (val value = args.firstOrNull()) {
                    is Map<*, *> -> value.entries.map { listOf(it.key, it.value) }
                    is List<*> -> value.mapIndexed { index, item -> listOf(index.toString(), item) }
                    else -> emptyList<Any?>()
                }
            },
            "assign" to NativeFunction { args ->
                val target = (args.firstOrNull() as? Map<*, *>)?.toMutableMap()
                    ?.let { source -> source.entries.associate { string(it.key) to it.value }.toMutableMap() }
                    ?: linkedMapOf<String, Any?>()
                args.drop(1).forEach { source ->
                    when (source) {
                        is Map<*, *> -> source.forEach { (key, value) -> target[string(key)] = value }
                        is List<*> -> source.forEachIndexed { index, value -> target[index.toString()] = value }
                        is String -> source.forEachIndexed { index, value -> target[index.toString()] = value.toString() }
                    }
                }
                target
            },
            "hasOwn" to NativeFunction { args ->
                val target = args.getOrNull(0)
                val key = string(args.getOrNull(1))
                when (target) {
                    is Map<*, *> -> target.containsKey(key)
                    is List<*> -> key.toIntOrNull()?.let { it in target.indices } ?: false
                    is String -> key.toIntOrNull()?.let { it in target.indices } ?: (key == "length")
                    else -> false
                }
            },
            "is" to NativeFunction { args -> strictEquals(args.getOrNull(0), args.getOrNull(1)) },
            "create" to NativeFunction { ShapeTrackedMap<String, Any?>() },
            "freeze" to NativeFunction { it.firstOrNull() ?: Undefined },
            "seal" to NativeFunction { it.firstOrNull() ?: Undefined }
        )
        env.values["setTimeout"] = NativeFunction { args -> scheduleTimer(args, false) }
        env.values["clearTimeout"] = NativeFunction { args -> cancelTimer(args.firstOrNull()); Undefined }
        env.values["setInterval"] = NativeFunction { args -> scheduleTimer(args, true) }
        env.values["clearInterval"] = NativeFunction { args -> cancelTimer(args.firstOrNull()); Undefined }
        return env
    }

    private fun number(value: Any?): Double = when (value) {
        null -> 0.0
        Undefined -> Double.NaN
        is Number -> value.toDouble()
        is Boolean -> if (value) 1.0 else 0.0
        is String -> if (value.isBlank()) 0.0 else value.trim().toDoubleOrNull() ?: Double.NaN
        else -> string(value).toDoubleOrNull() ?: Double.NaN
    }

    private fun string(value: Any?): String = when (value) {
        null -> "null"
        Undefined -> "undefined"
        is String -> value
        is Boolean -> value.toString()
        is Number -> if (value.toDouble() == 0.0) "0.0" else value.toString()
        is DomElement -> "[object HTMLElement]"
        is Map<*, *> -> "[object Object]"
        is List<*> -> value.joinToString(",") { if (it == null || it === Undefined) "" else string(it) }
        else -> value.toString()
    }

    private fun truthy(value: Any?): Boolean = when (value) {
        null, Undefined, false -> false
        is Number -> value.toDouble() != 0.0 && !value.toDouble().isNaN()
        is String -> value.isNotEmpty()
        else -> true
    }

    private fun typeOf(value: Any?): String = when (value) {
        Undefined -> "undefined"
        null -> "object"
        is Boolean -> "boolean"
        is Number -> "number"
        is String -> "string"
        is FunctionValue, is NativeFunction -> "function"
        else -> "object"
    }

    private fun binary(left: Any?, operator: String, right: Any?): Any? {
        val a = number(left)
        val b = number(right)
        return when (operator) {
            "+" -> if (left is String || right is String) string(left) + string(right) else a + b
            "-" -> a - b
            "*" -> a * b
            "/" -> a / b
            "%" -> a % b
            "**" -> a.pow(b)
            "==" -> looseEquals(left, right)
            "===" -> strictEquals(left, right)
            "!=" -> !looseEquals(left, right)
            "!==" -> !strictEquals(left, right)
            ">" -> if (left is String && right is String) left > right else a > b
            "<" -> if (left is String && right is String) left < right else a < b
            ">=" -> if (left is String && right is String) left >= right else a >= b
            "<=" -> if (left is String && right is String) left <= right else a <= b
            "in" -> when (right) {
                is Map<*, *> -> right.containsKey(string(left))
                is DomElement -> right.hasAttribute(string(left))
                else -> false
            }
            else -> Undefined
        }
    }

    private fun strictEquals(a: Any?, b: Any?): Boolean {
        if (a === Undefined || b === Undefined) return a === b
        if (a == null || b == null) return a == null && b == null
        if (a is Number && b is Number) return a.toDouble() == b.toDouble()
        if (a is String && b is String) return a == b
        if (a is Boolean && b is Boolean) return a == b
        return a === b
    }

    private fun looseEquals(a: Any?, b: Any?): Boolean {
        if (strictEquals(a, b)) return true
        if ((a == null || a === Undefined) && (b == null || b === Undefined)) return true
        if (a is Boolean || b is Boolean) return number(a) == number(b)
        if (a is Number && b is String || a is String && b is Number) return number(a) == number(b)
        return false
    }

    private fun getProperty(target: Any?, name: String): Any? = when (target) {
        is DocumentValue -> documentProperty(target.document, name)
        is WindowValue -> when (name) {
            "document" -> DocumentValue(target.document)
            "window", "self", "globalThis" -> target
            "location" -> mapOf("href" to "", "assign" to NativeFunction { Undefined })
            "addEventListener" -> NativeFunction { args -> if (args.size > 1) addListener(target.document.getDocumentElement(), string(args[0]), args[1]); Undefined }
            "removeEventListener" -> NativeFunction { args -> if (args.size > 1) removeListener(target.document.getDocumentElement(), string(args[0]), args[1]); Undefined }
            "setTimeout" -> NativeFunction { args -> scheduleTimer(args, false) }
            "clearTimeout" -> NativeFunction { args -> cancelTimer(args.firstOrNull()); Undefined }
            "setInterval" -> NativeFunction { args -> scheduleTimer(args, true) }
            "clearInterval" -> NativeFunction { args -> cancelTimer(args.firstOrNull()); Undefined }
            "innerWidth", "outerWidth", "innerHeight", "outerHeight" -> 0
            else -> Undefined
        }
        is DomElement -> elementProperty(target, name)
        is StyleValue -> styleProperty(target.element, name)
        is ClassListValue -> classListProperty(target.element, name)
        is EventValue -> when (name) {
            "type" -> target.type
            "target" -> target.target
            "currentTarget" -> target.currentTarget
            "defaultPrevented" -> target.defaultPrevented
            "preventDefault" -> NativeFunction { target.defaultPrevented = true; Undefined }
            "stopPropagation" -> NativeFunction { target.propagationStopped = true; Undefined }
            else -> Undefined
        }
        is Map<*, *> -> if (target.containsKey(name)) target[name] else Undefined
        is List<*> -> listProperty(target, name)
        is String -> stringProperty(target, name)
        else -> Undefined
    }

    private fun documentProperty(document: BrowserDocument, name: String): Any? = when (name) {
        "title" -> document.title
        "body" -> document.body
        "documentElement" -> document.getDocumentElement()
        "readyState" -> "complete"
        "URL", "documentURI" -> ""
        "getElementById" -> NativeFunction { document.getElementById(string(it.firstOrNull())) }
        "querySelector" -> NativeFunction { document.querySelector(string(it.firstOrNull())) }
        "querySelectorAll" -> NativeFunction { document.querySelectorAll(string(it.firstOrNull())) }
        "getElementsByTagName" -> NativeFunction { document.getElementsByTagName(string(it.firstOrNull())) }
        "getElementsByClassName" -> NativeFunction { document.getElementsByClassName(string(it.firstOrNull())) }
        "getElementsByName" -> NativeFunction { document.getElementsByName(string(it.firstOrNull())) }
        "createElement" -> NativeFunction { document.createElement(string(it.firstOrNull())) }
        "createTextNode" -> NativeFunction { document.createTextNode(string(it.firstOrNull())) }
        "addEventListener" -> NativeFunction { args -> if (args.size > 1) addListener(document.getDocumentElement(), string(args[0]), args[1]); Undefined }
        "removeEventListener" -> NativeFunction { args -> if (args.size > 1) removeListener(document.getDocumentElement(), string(args[0]), args[1]); Undefined }
        "dispatchEvent" -> NativeFunction { args ->
            val event = args.firstOrNull() as? EventValue
            if (event != null) dispatchEvent(document, event.target, event.type)
            true
        }
        else -> Undefined
    }

    private fun elementProperty(element: DomElement, name: String): Any? = when (name) {
        "tagName", "nodeName" -> if (element.tagName.startsWith("#")) element.tagName else element.tagName.uppercase()
        "localName" -> element.tagName
        "nodeType" -> if (element.tagName == "#text") 3 else 1
        "textContent", "innerText" -> element.getTextContent()
        "innerHTML" -> element.getInnerHTML()
        "outerHTML" -> element.serialize()
        "id" -> element.getAttribute("id").orEmpty()
        "className" -> element.getAttribute("class").orEmpty()
        "classList" -> ClassListValue(element)
        "style" -> StyleValue(element)
        "value" -> element.getAttribute("value").orEmpty()
        "name" -> element.getAttribute("name").orEmpty()
        "type" -> element.getAttribute("type").orEmpty()
        "href", "src", "alt", "title", "placeholder" -> element.getAttribute(name).orEmpty()
        "checked", "selected", "disabled", "multiple", "required" -> element.hasAttribute(name)
        "children" -> element.children.filter { it.tagName != "#text" }
        "childNodes" -> element.children
        "childElementCount" -> element.children.count { it.tagName != "#text" }
        "parentElement", "parentNode" -> element.parentElement ?: Undefined
        "firstElementChild" -> element.children.firstOrNull { it.tagName != "#text" } ?: Undefined
        "firstChild" -> element.children.firstOrNull() ?: Undefined
        "lastElementChild" -> element.children.lastOrNull { it.tagName != "#text" } ?: Undefined
        "lastChild" -> element.children.lastOrNull() ?: Undefined
        "nextElementSibling", "nextSibling" -> element.parentElement?.children?.let { siblings ->
            val n = siblings.indexOf(element)
            if (name == "nextElementSibling") siblings.drop(n + 1).firstOrNull { it.tagName != "#text" } else siblings.getOrNull(n + 1)
        } ?: Undefined
        "previousElementSibling", "previousSibling" -> element.parentElement?.children?.let { siblings ->
            val n = siblings.indexOf(element)
            if (name == "previousElementSibling") siblings.take(n).lastOrNull { it.tagName != "#text" } else siblings.getOrNull(n - 1)
        } ?: Undefined
        "attributes" -> element.attributes.toMap()
        "dataset" -> element.attributes.filterKeys { it.startsWith("data-") }
            .mapKeys { it.key.removePrefix("data-").split('-').mapIndexed { i, part -> if (i == 0) part else part.replaceFirstChar { c -> c.uppercase() } }.joinToString("") }
        "appendChild" -> NativeFunction { (it.firstOrNull() as? DomElement)?.let(element::appendChild) }
        "insertBefore" -> NativeFunction { args ->
            if (args.isNotEmpty() && args[0] is DomElement) element.insertBefore(args[0] as DomElement, args.getOrNull(1) as? DomElement) else Undefined
        }
        "removeChild" -> NativeFunction { (it.firstOrNull() as? DomElement)?.let(element::removeChild) }
        "replaceChild" -> NativeFunction { args ->
            if (args.size > 1 && args[0] is DomElement && args[1] is DomElement) {
                element.insertBefore(args[0] as DomElement, args[1] as DomElement)
                element.removeChild(args[1] as DomElement)
            }
            args.getOrNull(1)
        }
        "remove" -> NativeFunction { element.remove(); Undefined }
        "hasAttribute" -> NativeFunction { element.hasAttribute(string(it.firstOrNull())) }
        "setAttribute" -> NativeFunction { args -> if (args.size > 1) element.setAttribute(string(args[0]), string(args[1])); Undefined }
        "getAttribute" -> NativeFunction { element.getAttribute(string(it.firstOrNull())) }
        "removeAttribute" -> NativeFunction { element.removeAttribute(string(it.firstOrNull())); Undefined }
        "matches" -> NativeFunction { CssEngine.matches(element, string(it.firstOrNull())) }
        "closest" -> NativeFunction { args ->
            val selector = string(args.firstOrNull())
            var node: DomElement? = element
            while (node != null && !CssEngine.matches(node, selector)) node = node.parentElement
            node ?: Undefined
        }
        "querySelector" -> NativeFunction { args -> element.descendants().firstOrNull { CssEngine.matches(it, string(args.firstOrNull())) } }
        "querySelectorAll" -> NativeFunction { args -> element.descendants().filter { CssEngine.matches(it, string(args.firstOrNull())) }.toList() }
        "getElementsByTagName" -> NativeFunction { args ->
            val tag = string(args.firstOrNull()).lowercase()
            element.descendants().filter { tag == "*" || it.tagName == tag }.toList()
        }
        "getElementsByClassName" -> NativeFunction { args ->
            val classes = string(args.firstOrNull()).split(Regex("\\s+")).filter { it.isNotEmpty() }.toSet()
            element.descendants().filter { node ->
                val own = node.getAttribute("class").orEmpty().split(Regex("\\s+")).toSet()
                classes.all { it in own }
            }.toList()
        }
        "addEventListener" -> NativeFunction { args -> if (args.size > 1) addListener(element, string(args[0]), args[1]); Undefined }
        "removeEventListener" -> NativeFunction { args -> if (args.size > 1) removeListener(element, string(args[0]), args[1]); Undefined }
        "dispatchEvent" -> NativeFunction { args -> val event = args.firstOrNull() as? EventValue; if (event != null) dispatchEventForElement(element, event.type); true }
        "focus", "blur", "click", "submit", "scrollIntoView" -> NativeFunction { Undefined }
        else -> element.getAttribute(name) ?: Undefined
    }

    private fun styleProperty(element: DomElement, name: String): Any? {
        if (name == "cssText") return element.getAttribute("style").orEmpty()
        if (name == "setProperty") return NativeFunction { args -> updateStyle(element, string(args.getOrNull(0)), string(args.getOrNull(1))); Undefined }
        if (name == "getPropertyValue") return NativeFunction { args -> readStyle(element, string(args.firstOrNull())) }
        if (name == "removeProperty") return NativeFunction { args ->
            val previous = readStyle(element, string(args.firstOrNull()))
            updateStyle(element, string(args.firstOrNull()), null)
            previous
        }
        return readStyle(element, kebab(name)) ?: Undefined
    }

    private fun classListProperty(element: DomElement, name: String): Any? {
        val tokens = element.getAttribute("class").orEmpty().split(Regex("\\s+")).filter { it.isNotEmpty() }.toMutableSet()
        fun save() { element.setAttribute("class", tokens.joinToString(" ")) }
        return when (name) {
            "length" -> tokens.size
            "contains" -> NativeFunction { tokens.contains(string(it.firstOrNull())) }
            "add" -> NativeFunction { args -> args.forEach { tokens.add(string(it)) }; save(); Undefined }
            "remove" -> NativeFunction { args -> args.forEach { tokens.remove(string(it)) }; save(); Undefined }
            "toggle" -> NativeFunction { args ->
                val token = string(args.firstOrNull())
                val force = args.getOrNull(1) as? Boolean
                val shouldAdd = force ?: !tokens.contains(token)
                if (shouldAdd) tokens.add(token) else tokens.remove(token)
                save()
                shouldAdd
            }
            "item" -> NativeFunction { tokens.elementAtOrNull(number(it.firstOrNull()).toInt()) }
            "toString" -> NativeFunction { tokens.joinToString(" ") }
            else -> Undefined
        }
    }

    private fun readStyle(element: DomElement, property: String): String? {
        val key = kebab(property)
        return element.getAttribute("style").orEmpty().split(';').mapNotNull { declaration ->
            val colon = declaration.indexOf(':')
            if (colon <= 0) null else declaration.substring(0, colon).trim().lowercase() to declaration.substring(colon + 1).trim()
        }.lastOrNull { it.first == key }?.second
    }

    private fun updateStyle(element: DomElement, property: String, value: String?) {
        if (property == "cssText") {
            element.setAttribute("style", value.orEmpty())
            return
        }
        val key = kebab(property)
        val declarations = linkedMapOf<String, String>()
        element.getAttribute("style").orEmpty().split(';').forEach { declaration ->
            val colon = declaration.indexOf(':')
            if (colon > 0) declarations[declaration.substring(0, colon).trim().lowercase()] = declaration.substring(colon + 1).trim()
        }
        if (value == null || value.isEmpty()) declarations.remove(key) else declarations[key] = value
        element.setAttribute("style", declarations.entries.joinToString("; ") { it.key + ": " + it.value })
    }

    private fun kebab(value: String): String = value.replace(Regex("([a-z0-9])([A-Z])"), "$1-$2").lowercase()

    private fun listProperty(list: List<*>, name: String): Any? = when (name) {
        "length" -> list.size
        "push" -> NativeFunction { args ->
            @Suppress("UNCHECKED_CAST")
            val mutable = list as? MutableList<Any?>
            mutable?.addAll(args)
            mutable?.size ?: list.size
        }
        "pop" -> NativeFunction {
            @Suppress("UNCHECKED_CAST")
            val mutable = list as? MutableList<Any?>
            if (mutable != null && mutable.isNotEmpty()) mutable.removeAt(mutable.lastIndex) else Undefined
        }
        "shift" -> NativeFunction {
            @Suppress("UNCHECKED_CAST")
            val mutable = list as? MutableList<Any?>
            if (mutable != null && mutable.isNotEmpty()) mutable.removeAt(0) else Undefined
        }
        "unshift" -> NativeFunction { args ->
            @Suppress("UNCHECKED_CAST")
            val mutable = list as? MutableList<Any?>
            if (mutable != null) mutable.addAll(0, args)
            mutable?.size ?: list.size
        }
        "join" -> NativeFunction { args ->
            val separator = if (args.isEmpty() || args[0] === Undefined) "," else string(args[0])
            list.joinToString(separator) { if (it == null || it === Undefined) "" else string(it) }
        }
        "indexOf" -> NativeFunction { args ->
            val search = args.firstOrNull() ?: if (args.isEmpty()) Undefined else null
            val rawStart = if (args.size > 1) number(args[1]) else 0.0
            val from = when {
                rawStart.isNaN() -> 0
                rawStart >= Int.MAX_VALUE -> list.size
                rawStart <= Int.MIN_VALUE -> Int.MIN_VALUE
                else -> rawStart.toInt()
            }
            val start = if (from < 0) (list.size + from).coerceAtLeast(0) else from.coerceAtMost(list.size)
            (start until list.size).firstOrNull { strictEquals(list[it], search) } ?: -1
        }
        "lastIndexOf" -> NativeFunction { args ->
            val search = args.firstOrNull() ?: if (args.isEmpty()) Undefined else null
            val rawStart = if (args.size > 1) number(args[1]) else list.lastIndex.toDouble()
            val from = when {
                rawStart.isNaN() -> 0
                rawStart >= Int.MAX_VALUE -> list.lastIndex
                rawStart <= Int.MIN_VALUE -> Int.MIN_VALUE
                else -> rawStart.toInt()
            }
            val start = if (from < 0) list.size + from else from.coerceAtMost(list.lastIndex)
            (start downTo 0).firstOrNull { strictEquals(list[it], search) } ?: -1
        }
        "includes" -> NativeFunction { args ->
            val search = args.firstOrNull() ?: if (args.isEmpty()) Undefined else null
            val rawStart = if (args.size > 1) number(args[1]) else 0.0
            val from = when {
                rawStart.isNaN() -> 0
                rawStart >= Int.MAX_VALUE -> list.size
                rawStart <= Int.MIN_VALUE -> Int.MIN_VALUE
                else -> rawStart.toInt()
            }
            val start = if (from < 0) (list.size + from).coerceAtLeast(0) else from.coerceAtMost(list.size)
            (start until list.size).any {
                strictEquals(list[it], search) ||
                    (list[it] is Number && search is Number &&
                        (list[it] as Number).toDouble().isNaN() && search.toDouble().isNaN())
            }
        }
        "at" -> NativeFunction { args ->
            val index = number(args.firstOrNull()).toInt()
            list.getOrNull(if (index < 0) list.size + index else index) ?: Undefined
        }
        "findIndex" -> NativeFunction { args ->
            list.indices.firstOrNull { index ->
                truthy(invokeCallback(args.firstOrNull(), listOf(list[index], index, list)))
            } ?: -1
        }
        "findLast" -> NativeFunction { args ->
            list.indices.reversed().firstOrNull { truthy(invokeCallback(args.firstOrNull(), listOf(list[it], it, list))) }
                ?.let { list[it] } ?: Undefined
        }
        "findLastIndex" -> NativeFunction { args ->
            list.indices.reversed().firstOrNull { truthy(invokeCallback(args.firstOrNull(), listOf(list[it], it, list))) } ?: -1
        }
        "slice" -> NativeFunction { args -> sliceList(list, args.getOrNull(0), args.getOrNull(1)) }
        "flat" -> NativeFunction { args ->
            fun flatten(values: List<*>, depth: Int): List<Any?> = values.flatMap { item ->
                if (depth > 0 && item is List<*>) flatten(item, depth - 1) else listOf(item)
            }
            flatten(list, number(args.firstOrNull() ?: 1).toInt().coerceAtLeast(0))
        }
        "flatMap" -> NativeFunction { args ->
            list.mapIndexed { index, item -> invokeCallback(args.firstOrNull(), listOf(item, index, list)) }
                .flatMap { if (it is List<*>) it else listOf(it) }
        }
        "keys" -> NativeFunction { list.indices.toList() }
        "values" -> NativeFunction { list.toList() }
        "entries" -> NativeFunction { list.mapIndexed { index, item -> listOf(index, item) } }
        "fill" -> NativeFunction { args ->
            val mutable = list as? MutableList<Any?>
            val fillValue = args.firstOrNull() ?: Undefined
            val start = normalizeIndex(args.getOrNull(1), list.size)
            val end = normalizeIndex(args.getOrNull(2) ?: list.size, list.size)
            if (mutable != null) for (index in start until end) mutable[index] = fillValue
            mutable ?: list.mapIndexed { index, item -> if (index in start until end) fillValue else item }
        }
        "splice" -> NativeFunction { args ->
            val mutable = list as? MutableList<Any?> ?: return@NativeFunction emptyList<Any?>()
            val start = normalizeIndex(args.getOrNull(0), mutable.size)
            val count = number(args.getOrNull(1) ?: (mutable.size - start)).toInt().coerceIn(0, mutable.size - start)
            val removed = mutable.subList(start, start + count).toList()
            repeat(count) { mutable.removeAt(start) }
            if (args.size > 2) mutable.addAll(start, args.drop(2))
            removed
        }
        "concat" -> NativeFunction { args -> list.toMutableList().apply { args.forEach { if (it is List<*>) addAll(it) else add(it) } } }
        "reverse" -> NativeFunction {
            @Suppress("UNCHECKED_CAST")
            val mutable = list as? MutableList<Any?>
            if (mutable != null) mutable.reverse()
            mutable ?: list.reversed()
        }
        "map" -> NativeFunction { args -> list.mapIndexed { index, item -> invokeCallback(args.firstOrNull(), listOf(item, index, list)) } }
        "filter" -> NativeFunction { args -> list.filterIndexed { index, item -> truthy(invokeCallback(args.firstOrNull(), listOf(item, index, list))) } }
        "find" -> NativeFunction { args ->
            list.indices.firstOrNull { index ->
                truthy(invokeCallback(args.firstOrNull(), listOf(list[index], index, list)))
            }?.let { list[it] } ?: Undefined
        }
        "some" -> NativeFunction { args ->
            list.indices.any { index ->
                truthy(invokeCallback(args.firstOrNull(), listOf(list[index], index, list)))
            }
        }
        "every" -> NativeFunction { args ->
            list.indices.all { index ->
                truthy(invokeCallback(args.firstOrNull(), listOf(list[index], index, list)))
            }
        }
        "forEach" -> NativeFunction { args -> list.forEachIndexed { index, item -> invokeCallback(args.firstOrNull(), listOf(item, index, list)) }; Undefined }
        "reduce" -> NativeFunction { args ->
            val callback = args.firstOrNull()
            val hasInitialValue = args.size > 1
            if (list.isEmpty() && !hasInitialValue) {
                throw IllegalStateException("TypeError: Reduce of empty array with no initial value")
            }
            var accumulator = if (hasInitialValue) args[1] else list[0]
            val start = if (hasInitialValue) 0 else 1
            for (index in start until list.size) {
                accumulator = invokeCallback(callback, listOf(accumulator, list[index], index, list))
            }
            accumulator
        }
        "reduceRight" -> NativeFunction { args ->
            val callback = args.firstOrNull()
            val hasInitialValue = args.size > 1
            if (list.isEmpty() && !hasInitialValue) {
                throw IllegalStateException("TypeError: Reduce of empty array with no initial value")
            }
            var index = if (hasInitialValue) list.lastIndex else list.lastIndex - 1
            var accumulator = if (hasInitialValue) args[1] else list[list.lastIndex]
            while (index >= 0) {
                accumulator = invokeCallback(callback, listOf(accumulator, list[index], index, list))
                index--
            }
            accumulator
        }
        "sort" -> NativeFunction {
            @Suppress("UNCHECKED_CAST")
            val mutable = list as? MutableList<Any?>
            if (mutable != null) mutable.sortBy { string(it) }
            mutable ?: list.sortedBy { string(it) }
        }
        else -> name.toIntOrNull()?.let { list.getOrNull(it) } ?: Undefined
    }

    private fun stringProperty(value: String, name: String): Any? = when (name) {
        "length" -> value.length
        "toLowerCase", "toLocaleLowerCase" -> NativeFunction { value.lowercase() }
        "toUpperCase", "toLocaleUpperCase" -> NativeFunction { value.uppercase() }
        "trim", "trimStart", "trimEnd" -> NativeFunction {
            when (name) { "trimStart" -> value.trimStart(); "trimEnd" -> value.trimEnd(); else -> value.trim() }
        }
        "charAt" -> NativeFunction { value.getOrNull(number(it.firstOrNull()).toInt())?.toString() ?: "" }
        "charCodeAt" -> NativeFunction { value.getOrNull(number(it.firstOrNull()).toInt())?.code ?: Double.NaN }
        "indexOf" -> NativeFunction { args -> value.indexOf(string(args.firstOrNull()), number(args.getOrNull(1)).toInt().coerceAtLeast(0)) }
        "lastIndexOf" -> NativeFunction { args -> value.lastIndexOf(string(args.firstOrNull())) }
        "includes" -> NativeFunction { args -> value.contains(string(args.firstOrNull())) }
        "startsWith" -> NativeFunction { args -> value.startsWith(string(args.firstOrNull()), number(args.getOrNull(1)).toInt().coerceAtLeast(0)) }
        "endsWith" -> NativeFunction { args -> value.endsWith(string(args.firstOrNull())) }
        "slice" -> NativeFunction { args -> sliceString(value, args.getOrNull(0), args.getOrNull(1)) }
        "substring" -> NativeFunction { args ->
            val a = number(args.getOrNull(0)).toInt().coerceIn(0, value.length)
            val b = number(args.getOrNull(1) ?: value.length).toInt().coerceIn(0, value.length)
            value.substring(minOf(a, b), maxOf(a, b))
        }
        "split" -> NativeFunction { args ->
            val separator = args.firstOrNull()
            if (separator == null || separator === Undefined) listOf(value)
            else if (string(separator).isEmpty()) value.map { it.toString() }
            else value.split(string(separator))
        }
        "replace" -> NativeFunction { args -> value.replace(string(args.getOrNull(0)), string(args.getOrNull(1))) }
        "replaceAll" -> NativeFunction { args -> value.replace(string(args.getOrNull(0)), string(args.getOrNull(1))) }
        "padStart", "padEnd" -> NativeFunction { args ->
            val targetLength = number(args.firstOrNull()).toInt().coerceAtLeast(0)
            val fillValue = args.getOrNull(1)
            val fill = string(if (fillValue == null || fillValue === Undefined) " " else fillValue)
            if (value.length >= targetLength || fill.isEmpty()) value
            else {
                val padding = fill.repeat((targetLength - value.length + fill.length - 1) / fill.length)
                    .take(targetLength - value.length)
                if (name == "padStart") padding + value else value + padding
            }
        }
        "toString", "valueOf" -> NativeFunction { value }
        else -> Undefined
    }

    private fun sliceList(list: List<*>, startValue: Any?, endValue: Any?): List<Any?> {
        val start = normalizeIndex(startValue, list.size)
        val end = normalizeIndex(endValue ?: list.size, list.size)
        return list.subList(start.coerceAtMost(end), end)
    }

    private fun sliceString(value: String, startValue: Any?, endValue: Any?): String {
        val start = normalizeIndex(startValue, value.length)
        val end = normalizeIndex(endValue ?: value.length, value.length)
        return value.substring(start.coerceAtMost(end), end)
    }

    private fun normalizeIndex(value: Any?, size: Int): Int {
        val n = if (value == null || value === Undefined) 0 else number(value).toInt()
        return if (n < 0) (size + n).coerceAtLeast(0) else n.coerceAtMost(size)
    }

    private fun invokeCallback(callback: Any?, args: List<Any?>, thisValue: Any? = Undefined): Any? = when (callback) {
        is NativeFunction -> callback.invoke(args)
        is FunctionValue -> invokeUserFunction(callback, args, thisValue)
        else -> Undefined
    }

    private fun invokeUserFunction(function: FunctionValue, args: List<Any?>, thisValue: Any? = Undefined): Any? {
        val signature = args.joinToString("|") { typeOf(it) }
        val specialization = function.specializations.getOrPut(signature) { FunctionSpecialization() }
        specialization.calls++
        // Bound per-function feedback memory while keeping the selected entry in
        // this invocation's local variable (safe for re-entrant calls).
        while (function.specializations.size > 8) {
            val iterator = function.specializations.entries.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
        // A monomorphic parameter-only hot function can execute directly in
        // the tagged-value VM. Such programs contain no lexical-load opcode,
        // so allocating a fresh call Environment on every invocation is unnecessary.
        val parameterOnlyProgram = specialization.program?.takeIf { program ->
            !specialization.returnTypeChanged &&
                specialization.expression != null &&
                program.instructions.none { it.opcode == 9 }
        }
        if (parameterOnlyProgram != null) {
            val result = executeNumericProgram(parameterOnlyProgram, function.closure, args)
            val resultType = typeOf(result)
            val previousType = specialization.observedReturnType
            if (previousType == null) specialization.observedReturnType = resultType
            else if (previousType != resultType) specialization.returnTypeChanged = true
            if (!specialization.returnTypeChanged) return result
            specialization.program = null
        }
        // Branch-specialized return functions can use the same frame-free path
        // when every condition and arm depends only on formal parameters/constants.
        // Any lexical load (including captured variables and the receiver) forces
        // the normal call-frame path so closure lookup and receiver semantics stay intact.
        val parameterOnlyBranch = specialization.branchProgram?.takeIf { branch ->
            !specialization.returnTypeChanged &&
                branch.arms.all { arm ->
                    arm.condition.instructions.none { it.opcode == 9 } &&
                        arm.result.instructions.none { it.opcode == 9 }
                } &&
                branch.fallback.instructions.none { it.opcode == 9 }
        }
        if (parameterOnlyBranch != null) {
            var selected = parameterOnlyBranch.fallback
            for (arm in parameterOnlyBranch.arms) {
                if (truthy(executeNumericProgram(arm.condition, function.closure, args))) {
                    selected = arm.result
                    break
                }
            }
            val result = executeNumericProgram(selected, function.closure, args)
            val resultType = typeOf(result)
            val selectedArm = parameterOnlyBranch.arms.firstOrNull { it.result === selected }
            val previousType = if (selectedArm == null) parameterOnlyBranch.fallbackObservedReturnType else selectedArm.observedReturnType
            if (previousType == null) {
                if (selectedArm == null) parameterOnlyBranch.fallbackObservedReturnType = resultType
                else selectedArm.observedReturnType = resultType
            } else if (previousType != resultType) {
                specialization.returnTypeChanged = true
            }
            if (!specialization.returnTypeChanged) return result
            specialization.branchProgram = null
        }

        val local = Environment(function.closure)
        local.values["this"] = thisValue
        function.parameters.forEachIndexed { index, name ->
            local.values[name] = if (index in args.indices) args[index] else Undefined
        }

        return Parser(emptyList(), function.closure)
            .invokeFunctionBody(function, args, thisValue, local, specialization)
    }

    private fun addListener(element: DomElement, type: String, callback: Any?) {
        listeners.getOrPut(element) { linkedMapOf() }.getOrPut(type) { mutableListOf() }.add(callback)
    }

    private fun removeListener(element: DomElement, type: String, callback: Any?) {
        listeners[element]?.get(type)?.remove(callback)
    }

    private fun dispatchEventForElement(element: DomElement, type: String) {
        val event = EventValue(type, element)
        var node: DomElement? = element
        while (node != null) {
            event.currentTarget = node
            listeners[node]?.get(type)?.toList()?.forEach { invokeCallback(it, listOf(event), node) }
            if (event.propagationStopped) break
            node = node.parentElement
        }
    }

    private fun jsonStringify(value: Any?): String = when (value) {
        null, Undefined -> "null"
        is String -> JSONObject.quote(value)
        is Number, is Boolean -> value.toString()
        is List<*> -> JSONArray().also { array -> value.forEach { array.put(jsonValue(it)) } }.toString()
        is Map<*, *> -> JSONObject().also { obj -> value.forEach { (k, v) -> obj.put(string(k), jsonValue(v)) } }.toString()
        else -> JSONObject.quote(string(value))
    }

    private fun jsonValue(value: Any?): Any = when (value) {
        null, Undefined -> JSONObject.NULL
        is Map<*, *> -> JSONObject().also { obj -> value.forEach { (k, v) -> obj.put(string(k), jsonValue(v)) } }
        is List<*> -> JSONArray().also { array -> value.forEach { array.put(jsonValue(it)) } }
        else -> value
    }

    private fun jsonParse(source: String): Any? {
        val trimmed = source.trim()
        return when {
            trimmed.startsWith("{") -> fromJson(JSONObject(trimmed))
            trimmed.startsWith("[") -> fromJson(JSONArray(trimmed))
            else -> fromJson(org.json.JSONTokener(trimmed).nextValue())
        }
    }

    private fun fromJson(value: Any?): Any? = when (value) {
        JSONObject.NULL -> null
        is JSONObject -> {
            val result = linkedMapOf<String, Any?>()
            value.keys().forEach { key -> result[key] = fromJson(value.get(key)) }
            result
        }
        is JSONArray -> (0 until value.length()).map { fromJson(value.get(it)) }
        else -> value
    }

    private class Lexer(private val source: String) {
        private val operators = listOf(
            "===", "!==", ">>>", "**=", "==", "!=", "<=", ">=", "++", "--",
            "+=", "-=", "*=", "/=", "%=", "&&", "||", "??", "?.", "**",
            "<<", ">>", "=>", "..."
        )

        fun scan(): List<Token> {
            val result = mutableListOf<Token>()
            var index = 0
            while (index < source.length) {
                val c = source[index]
                if (c.isWhitespace()) { index++; continue }
                if (source.startsWith("//", index)) {
                    val end = source.indexOf('\n', index + 2)
                    index = if (end < 0) source.length else end + 1
                    continue
                }
                if (source.startsWith("/*", index)) {
                    val end = source.indexOf("*/", index + 2)
                    index = if (end < 0) source.length else end + 2
                    continue
                }
                if (c == '"' || c == '\'') {
                    val quote = c
                    index++
                    val value = StringBuilder()
                    while (index < source.length && source[index] != quote) {
                        if (source[index] == '\\' && index + 1 < source.length) {
                            index++
                            value.append(when (val escaped = source[index++]) {
                                'n' -> '\n'; 'r' -> '\r'; 't' -> '\t'; 'b' -> '\b'
                                'f' -> '\u000c'; 'v' -> '\u000b'; '0' -> '\u0000'
                                else -> escaped
                            })
                        } else value.append(source[index++])
                    }
                    if (index < source.length) index++
                    result += Token(value.toString(), 2)
                    continue
                }
                if (c.code == 96) {
                    index++
                    val value = StringBuilder()
                    while (index < source.length && source[index].code != 96) {
                        if (source[index] == '\\' && index + 1 < source.length) index++
                        value.append(source[index++])
                    }
                    if (index < source.length) index++
                    result += Token(value.toString(), 2)
                    continue
                }
                if (c.isDigit() || (c == '.' && index + 1 < source.length && source[index + 1].isDigit())) {
                    val start = index
                    if (source.startsWith("0x", index, true)) {
                        index += 2
                        while (index < source.length && source[index].digitToIntOrNull(16) != null) index++
                        val raw = source.substring(start + 2, index)
                        result += Token(raw.toLongOrNull(16)?.toDouble()?.toString() ?: "NaN", 1)
                    } else {
                        while (index < source.length && (source[index].isDigit() || source[index] == '.')) index++
                        if (index < source.length && (source[index] == 'e' || source[index] == 'E')) {
                            index++
                            if (index < source.length && (source[index] == '+' || source[index] == '-')) index++
                            while (index < source.length && source[index].isDigit()) index++
                        }
                        result += Token(source.substring(start, index), 1)
                    }
                    continue
                }
                if (c.isLetter() || c == '_' || c == '$') {
                    val start = index++
                    while (index < source.length && (source[index].isLetterOrDigit() || source[index] == '_' || source[index] == '$')) index++
                    result += Token(source.substring(start, index), 0)
                    continue
                }
                val operator = operators.firstOrNull { source.startsWith(it, index) }
                if (operator != null) {
                    result += Token(operator, 3)
                    index += operator.length
                } else {
                    result += Token(c.toString(), 3)
                    index++
                }
            }
            result += Token("<eof>", 4)
            return result
        }
    }

    private class Parser(private val tokens: List<Token>, private val environment: Environment) {
        private val propertyCaches = HashMap<Int, PropertyInlineCache>()
        private val objectShapes = IdentityHashMap<Map<*, *>, HiddenClassShape>()
        private val objectShapeVersions = IdentityHashMap<Map<*, *>, Int>()
        private val internedShapes = HashMap<List<String>, HiddenClassShape>()
        private var nextShapeId = 1
        // Call-site-local polymorphic inline caches persist while this script's
        // Parser executes (including repeated calls inside loops).
        private val callSiteCaches = HashMap<Int, CallSiteInlineCache>()

        private var index = 0
        private var evaluating = true
        private var statementCount = 0

        private fun current(): Token = tokens.getOrElse(index) { Token("<eof>", 4) }
        private fun at(text: String): Boolean = current().text == text
        private fun take(): Token = current().also { if (index < tokens.size - 1) index++ }
        private fun eat(vararg values: String): Boolean {
            if (current().text in values) { index++; return true }
            return false
        }
        private fun requireToken(value: String) {
            check(eat(value)) { "SyntaxError: expected " + value + ", found " + current().text }
        }
        private fun identifier(): String {
            val token = take()
            check(token.kind == 0) { "SyntaxError: identifier expected" }
            return token.text
        }

        fun program() {
            while (current().kind != 4) {
                check(++statementCount <= 50_000) { "Execution limit exceeded" }
                statement()
            }
        }

        fun invokeFunctionBody(
            function: FunctionValue,
            args: List<Any?>,
            thisValue: Any?,
            local: Environment,
            specialization: FunctionSpecialization
        ): Any? {
            val body = function.body.trim()
            // Tier up a bounded if / else-if / else return chain. Each condition
            // and result is a separate bytecode region; unselected arms never execute.
            if (specialization.calls >= FUNCTION_HOT_THRESHOLD &&
                !specialization.returnTypeChanged && specialization.branchProgram == null) {
                // Compile up to eight parameter/constant-only return arms. The
                // fallback interpreter remains authoritative for unsupported syntax.
                val chain = Regex("""^if\s*\(([^()]*)\)\s*return\s+([^;]+);((?:\s*else\s+if\s*\([^()]*\)\s*return\s+[^;]+;){0,7})\s*else\s+return\s+([^;]+);$""")
                    .matchEntire(body)
                if (chain != null) {
                    val arms = mutableListOf<BranchArm>()
                    val firstCondition = compileNumericExpression(chain.groupValues[1], function.parameters)
                    val firstResult = compileNumericExpression(chain.groupValues[2], function.parameters)
                    if (firstCondition != null && firstResult != null) {
                        arms += BranchArm(firstCondition, firstResult)
                        val additional = Regex("""else\s+if\s*\(([^()]*)\)\s*return\s+([^;]+);""")
                        var valid = true
                        for (armMatch in additional.findAll(chain.groupValues[3])) {
                            val condition = compileNumericExpression(armMatch.groupValues[1], function.parameters)
                            val result = compileNumericExpression(armMatch.groupValues[2], function.parameters)
                            if (condition == null || result == null) {
                                valid = false
                                break
                            }
                            arms += BranchArm(condition, result)
                        }
                        val fallback = compileNumericExpression(chain.groupValues[4], function.parameters)
                        if (valid && fallback != null && arms.size in 1..8) {
                            specialization.branchProgram = BranchProgram(arms, fallback)
                        }
                    }
                }
            }
            specialization.branchProgram?.let { branch ->
                var selected = branch.fallback
                for (arm in branch.arms) {
                    if (truthy(executeNumericProgram(arm.condition, local, args))) {
                        selected = arm.result
                        break
                    }
                }
                val result = executeNumericProgram(selected, local, args)
                val resultType = typeOf(result)
                val selectedArm = branch.arms.firstOrNull { it.result === selected }
                val previousType = if (selectedArm == null) branch.fallbackObservedReturnType else selectedArm.observedReturnType
                if (previousType == null) {
                    if (selectedArm == null) branch.fallbackObservedReturnType = resultType
                    else selectedArm.observedReturnType = resultType
                } else if (previousType != resultType) {
                    specialization.returnTypeChanged = true
                }
                if (!specialization.returnTypeChanged) return result
                specialization.branchProgram = null
            }
            // Simple side-effect-free return expressions use the expression tier.
            // Unsupported expressions retain the interpreter fallback.
            if (specialization.calls >= FUNCTION_HOT_THRESHOLD &&
                !specialization.returnTypeChanged &&
                body.startsWith("return ") && body.endsWith(";")) {
                val expression = body.removePrefix("return ").dropLast(1).trim()
                // Compile independently for each observed argument-type signature.
                // Lexical guards are refreshed against the current call frame.
                if (!specialization.compilationAttempted) {
                    specialization.compilationAttempted = true
                    specialization.expression = expression
                    specialization.program = compileNumericExpression(expression, function.parameters)
                }
                val program = specialization.program
                    .takeIf { specialization.expression == expression }
                val compiledResult = program?.let { executeNumericProgram(it, local, args) }
                // Unsupported syntax and failed guards use the interpreter unchanged.
                val result = compiledResult ?: evaluateExpression(expression, local)
                val resultType = typeOf(result)
                val previousType = specialization.observedReturnType
                if (previousType == null) {
                    specialization.observedReturnType = resultType
                } else if (previousType != resultType) {
                    // Invalidate only this argument signature; other cached signatures survive.
                    specialization.returnTypeChanged = true
                }
                return result
            }
            return try {
                runProgram(function.body, local)
                Undefined
            } catch (result: ReturnSignal) {
                result.result
            }
        }

        private fun statement() {
            when {
                eat(";") -> Unit
                eat("{") -> {
                    val body = captureBlockBody()
                    if (evaluating) runProgram(body, environment)
                }
                eat("let", "const", "var") -> {
                    do {
                        val name = identifier()
                        val value = if (eat("=")) resolve(expression()) else Undefined
                        if (evaluating) environment.values[name] = value
                    } while (eat(","))
                    eat(";")
                }
                eat("function") -> {
                    val name = identifier()
                    val (parameters, body) = functionBody()
                    if (evaluating) environment.values[name] = FunctionValue(parameters, body, environment)
                }
                eat("if") -> {
                    requireToken("(")
                    val condition = truthy(resolve(expression()))
                    requireToken(")")
                    val previous = evaluating
                    evaluating = previous && condition
                    try { statement() } finally { evaluating = previous }
                    if (eat("else")) {
                        evaluating = previous && !condition
                        try { statement() } finally { evaluating = previous }
                    }
                }
                eat("while") -> {
                    val condition = parenthesizedSource()
                    val body = statementSource()
                    if (evaluating) {
                        val compiled = runHotNumericLoop(condition, body, environment)
                        if (compiled == null) {
                            var guard = 0
                            while (truthy(evaluateExpression(condition, environment))) {
                                check(++guard <= 10_000) { "Loop limit exceeded" }
                                try { runProgram(body, environment) }
                                catch (_: ContinueSignal) { }
                                catch (_: BreakSignal) { break }
                            }
                        }
                    }
                }
                eat("do") -> {
                    val body = statementSource()
                    requireToken("while")
                    val condition = parenthesizedSource()
                    eat(";")
                    if (evaluating) {
                        val compiled = runHotNumericDoWhileLoop(condition, body, environment)
                        if (compiled == null) {
                            var guard = 0
                            do {
                                check(++guard <= 10_000) { "Loop limit exceeded" }
                                try { runProgram(body, environment) }
                                catch (_: ContinueSignal) { }
                                catch (_: BreakSignal) { break }
                            } while (truthy(evaluateExpression(condition, environment)))
                        }
                    }
                }
                eat("for") -> {
                    val header = parenthesizedSource()
                    val body = statementSource()
                    if (evaluating) executeFor(header, body)
                }
                eat("return") -> {
                    val value = if (at(";") || at("}") || current().kind == 4) Undefined else resolve(expression())
                    eat(";")
                    if (evaluating) throw ReturnSignal(value)
                }
                eat("break") -> { eat(";"); if (evaluating) throw BreakSignal() }
                eat("continue") -> { eat(";"); if (evaluating) throw ContinueSignal() }
                eat("throw") -> {
                    val value = resolve(expression())
                    eat(";")
                    if (evaluating) throw IllegalStateException(string(value))
                }
                eat("try") -> {
                    val body = statementSource()
                    try {
                        if (evaluating) runProgram(body, environment)
                    } catch (failure: Exception) {
                        if (eat("catch")) {
                            val parameter = if (eat("(")) {
                                val name = identifier()
                                requireToken(")")
                                name
                            } else "error"
                            val catchBody = statementSource()
                            if (evaluating) {
                                val local = Environment(environment)
                                local.values[parameter] = failure.message ?: "Error"
                                runProgram(catchBody, local)
                            }
                        } else throw failure
                    }
                    if (eat("finally")) {
                        val finalBody = statementSource()
                        if (evaluating) runProgram(finalBody, environment)
                    }
                }
                eat("debugger") -> eat(";")
                else -> { expression(); eat(";") }
            }
        }

        private fun executeHotFor(conditionSource: String, updateSource: String, bodySource: String): Boolean? {
            val body = bodySource.trim()
            val update = parseLoopUpdate(updateSource) ?: return null
            if (environment.findOwner(update.variable) == null) return null
            val key = "for|" + conditionSource.trim() + "|" + updateSource.trim() + "|" + body
            val entry = hotLoops.getOrPut(key) { HotLoopEntry() }
            entry.hits++
            if (!entry.attempted && entry.hits >= 2) {
                entry.attempted = true
                entry.program = compileLoopProgram(conditionSource, update, body, mode = 2)
            }
            while (hotLoops.size > MAX_HOT_LOOPS) {
                val iterator = hotLoops.entries.iterator()
                if (!iterator.hasNext()) break
                iterator.next()
                iterator.remove()
            }
            val program = entry.program ?: return null
            executeControlFlowProgram(program, environment)
            return true
        }

        private fun executeFor(header: String, body: String) {
            val operator = findForEachOperator(header)
            if (operator != null) {
                val left = header.substring(0, operator.first).trim()
                val right = header.substring(operator.first + operator.second.length).trim()
                val declaration = left.split(Regex("\\s+")).filter { it.isNotEmpty() }
                val declared = declaration.size > 1 && declaration.first() in setOf("let", "const", "var")
                val variable = declaration.lastOrNull() ?: return
                val iterable = evaluateExpression(right, environment)
                val values: List<Any?> = if (operator.second == "in") {
                    when (iterable) {
                        is Map<*, *> -> iterable.keys.toList()
                        is List<*> -> iterable.indices.map { it.toString() }
                        is String -> iterable.indices.map { it.toString() }
                        else -> emptyList()
                    }
                } else {
                    when (iterable) {
                        is List<*> -> iterable.toList()
                        is String -> iterable.map { it.toString() }
                        is Map<*, *> -> iterable.entries.map { entry ->
                            linkedMapOf<String, Any?>("0" to entry.key, "1" to entry.value, "length" to 2)
                        }
                        else -> emptyList()
                    }
                }
                var guard = 0
                for (value in values) {
                    check(++guard <= 10_000) { "Loop limit exceeded" }
                    if (declared) environment.values[variable] = value else environment.set(variable, value)
                    try { runProgram(body, environment) }
                    catch (_: ContinueSignal) { continue }
                    catch (_: BreakSignal) { break }
                }
                return
            }
            val parts = splitForHeader(header)
            if (parts.size != 3) return
            runProgram(parts[0] + ";", environment)
            if (parts[1].isNotBlank() && parts[2].isNotBlank()) {
                val hot = executeHotFor(parts[1], parts[2], body)
                if (hot != null) return
            }
            var guard = 0
            while (parts[1].isBlank() || truthy(evaluateExpression(parts[1], environment))) {
                check(++guard <= 10_000) { "Loop limit exceeded" }
                try { runProgram(body, environment) }
                catch (_: ContinueSignal) { }
                catch (_: BreakSignal) { break }
                if (parts[2].isNotBlank()) evaluateExpression(parts[2], environment)
            }
        }

        private fun findForEachOperator(header: String): Pair<Int, String>? {
            var quote = '\u0000'
            var escaped = false
            var depth = 0
            var index = 0
            while (index < header.length) {
                val c = header[index]
                if (quote != '\u0000') {
                    if (escaped) escaped = false
                    else if (c == '\\') escaped = true
                    else if (c == quote) quote = '\u0000'
                } else when {
                    c == '"' || c == '\'' -> quote = c
                    c == '(' || c == '[' || c == '{' -> depth++
                    c == ')' || c == ']' || c == '}' -> depth--
                    depth == 0 && header.startsWith(" of ", index) -> return index + 1 to "of"
                    depth == 0 && header.startsWith(" in ", index) -> return index + 1 to "in"
                }
                index++
            }
            return null
        }

        private fun splitForHeader(header: String): List<String> {
            val result = mutableListOf<String>()
            var depth = 0
            var start = 0
            for (i in header.indices) {
                when (header[i]) {
                    '(', '[', '{' -> depth++
                    ')', ']', '}' -> depth--
                    ';' -> if (depth == 0) { result += header.substring(start, i).trim(); start = i + 1 }
                }
            }
            result += header.substring(start).trim()
            return result
        }

        private fun statementSource(): String {
            val start = index
            skipStatement()
            return render(tokens.subList(start, index))
        }

        private fun skipStatement() {
            if (eat(";")) return
            if (eat("{")) { skipBlock(); return }
            if (eat("if")) {
                skipParentheses()
                skipStatement()
                if (eat("else")) skipStatement()
                return
            }
            if (eat("while", "for", "switch", "catch")) {
                skipParentheses()
                skipStatement()
                return
            }
            var parens = 0
            var brackets = 0
            var braces = 0
            while (current().kind != 4) {
                val text = current().text
                if (text == ";" && parens == 0 && brackets == 0 && braces == 0) { index++; break }
                if (text == "}" && parens == 0 && brackets == 0 && braces == 0) break
                when (text) {
                    "(" -> parens++
                    ")" -> parens = (parens - 1).coerceAtLeast(0)
                    "[" -> brackets++
                    "]" -> brackets = (brackets - 1).coerceAtLeast(0)
                    "{" -> braces++
                    "}" -> braces--
                }
                index++
            }
        }

        private fun skipParentheses() {
            if (!eat("(")) return
            var depth = 1
            while (depth > 0 && current().kind != 4) {
                when (take().text) { "(" -> depth++; ")" -> depth-- }
            }
        }

        private fun skipBlock() {
            var depth = 1
            while (depth > 0 && current().kind != 4) {
                when (take().text) { "{" -> depth++; "}" -> depth-- }
            }
        }

        private fun parenthesizedSource(): String {
            requireToken("(")
            val start = index
            var depth = 1
            while (depth > 0 && current().kind != 4) {
                when (take().text) { "(" -> depth++; ")" -> depth-- }
            }
            check(depth == 0) { "SyntaxError: unterminated expression" }
            return render(tokens.subList(start, index - 1))
        }

        private fun captureBlockBody(): String {
            var depth = 1
            val body = mutableListOf<Token>()
            while (depth > 0 && current().kind != 4) {
                val token = take()
                if (token.text == "{") depth++
                if (token.text == "}") depth--
                if (depth > 0) body += token
            }
            check(depth == 0) { "SyntaxError: unterminated block" }
            return render(body)
        }

        private fun functionBody(): Pair<List<String>, String> {
            requireToken("(")
            val parameters = mutableListOf<String>()
            if (!at(")")) do { parameters += identifier() } while (eat(","))
            requireToken(")")
            requireToken("{")
            return parameters to captureBlockBody()
        }

        private fun render(source: List<Token>): String = source.joinToString(" ") { token ->
            if (token.kind == 2) "\"" + token.text.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\""
            else token.text
        }

        private fun runProgram(source: String, env: Environment) {
            Parser(compile(source).tokens, env).program()
        }

        private fun evaluateExpression(source: String, env: Environment): Any? {
            if (source.isBlank()) return Undefined
            val hotResult = runHotNumericExpression(source, env)
            if (hotResult != null) return hotResult
            val parser = Parser(compile(source).tokens, env)
            return parser.resolve(parser.expression())
        }

        // Execute a call-bearing expression from loop bytecode. User functions
        // still pass through invokeUserFunction, so their per-signature feedback
        // and optimized return tiers remain active.
        fun evaluateExpressionForBytecode(): Any? = resolve(expression())

        // Intern object layouts into hidden-class-like shapes. A changed key layout
        // transitions the object to another shape; values are not part of the shape.
        private fun shapeFor(target: Map<*, *>): HiddenClassShape {
            val current = objectShapes[target]
            if (target is ShapeTrackedMap<*, *>) {
                val version = target.shapeVersion
                if (current != null && objectShapeVersions[target] == version) return current
                val keys = if (target is ShapeTrackedMap<*, *>) target.keysInSlotOrder().mapNotNull { it as? String } else target.keys.mapNotNull { it as? String }
                val shape = internedShapes.getOrPut(keys) {
                    HiddenClassShape(nextShapeId++, keys, keys.withIndex().associate { it.value to it.index })
                }
                objectShapes[target] = shape
                objectShapeVersions[target] = version
                return shape
            }
            val keys = target.keys.mapNotNull { it as? String }
            if (current != null && current.keys == keys) return current
            val shape = internedShapes.getOrPut(keys) {
                HiddenClassShape(nextShapeId++, keys, keys.withIndex().associate { it.value to it.index })
            }
            objectShapes[target] = shape
            return shape
        }

        // Shape-based polymorphic inline cache. Different objects with the same ordered
        // property layout share a guard. The Map-backed object model still performs
        // the final keyed load; a later slot-backed object representation can use offset.
        private fun getPropertyAtSite(target: Any?, name: String, site: Int): Any? {
            if (target !is Map<*, *>) return getProperty(target, name)
            val shape = shapeFor(target)
            val offset = shape.offsets[name] ?: return Undefined
            val cache = propertyCaches.getOrPut(site) { PropertyInlineCache() }
            if (!cache.megamorphic) {
                val hit = cache.entries.any { it.shapeId == shape.id && it.name == name && it.offset == offset }
                if (!hit) {
                    if (cache.entries.size < 4) cache.entries += PropertyCacheEntry(shape.id, name, offset)
                    else { cache.entries.clear(); cache.megamorphic = true }
                }
            }
            // A shape guard makes the cached offset safe for slot-backed objects.
            // This avoids hashing/string key lookup on the hot property-read path.
            if (target is ShapeTrackedMap<*, *>) {
                val cached = cache.entries.any { it.shapeId == shape.id && it.name == name && it.offset == offset }
                return if (cached) target.getSlot(offset) ?: if (target.containsKey(name)) target[name] else Undefined
                else if (target.containsKey(name)) target[name] else Undefined
            }
            return if (target.containsKey(name)) target[name] else Undefined
        }

        // Shape-guarded writes use the cached slot only for an existing property.
        // Adding a property deliberately goes through the generic path so the map
        // can transition to a new shape and invalidate old offset assumptions.
        private fun setPropertyAtSite(target: Any?, name: String, value: Any?, site: Int) {
            if (target !is ShapeTrackedMap<*, *>) {
                setProperty(target, name, value)
                return
            }
            val shape = shapeFor(target)
            val offset = shape.offsets[name]
            if (offset == null) {
                setProperty(target, name, value)
                return
            }
            val cache = propertyCaches.getOrPut(site) { PropertyInlineCache() }
            if (cache.megamorphic) {
                setProperty(target, name, value)
                return
            }
            val hit = cache.entries.any { it.shapeId == shape.id && it.name == name && it.offset == offset }
            if (!hit) {
                if (cache.entries.size < 4) cache.entries += PropertyCacheEntry(shape.id, name, offset)
                else {
                    cache.entries.clear()
                    cache.megamorphic = true
                    setProperty(target, name, value)
                    return
                }
            }
            @Suppress("UNCHECKED_CAST")
            val slotMap = target as ShapeTrackedMap<String, Any?>
            if (!slotMap.setSlot(offset, value)) setProperty(target, name, value)
        }

        private fun resolve(value: Any?): Any? {
            if (!evaluating) return Undefined
            return when (value) {
                is Reference -> environment.get(value.name)
                is PropertyReference -> getPropertyAtSite(value.target, value.name, value.site)
                else -> value
            }
        }

        private fun expression(): Any? = assignment()

        private fun assignment(): Any? {
            val left = conditional()
            if (eat("=", "+=", "-=", "*=", "/=", "%=")) {
                val operator = tokens[index - 1].text
                val right = resolve(assignment())
                if (evaluating) {
                    val value = if (operator == "=") right else binary(resolve(left), operator.dropLast(1), right)
                    when (left) {
                        is Reference -> environment.set(left.name, value)
                        is PropertyReference -> setPropertyAtSite(left.target, left.name, value, left.site)
                    }
                    return value
                }
                return Undefined
            }
            return left
        }

        private fun conditional(): Any? {
            val condition = logicOr()
            if (!eat("?")) return condition
            val test = truthy(resolve(condition))
            val previous = evaluating
            evaluating = previous && test
            val yes = expression()
            requireToken(":")
            evaluating = previous && !test
            val no = expression()
            evaluating = previous
            return if (previous) resolve(if (test) yes else no) else Undefined
        }

        private fun logicOr(): Any? {
            var left = logicAnd()
            while (eat("||", "??")) {
                val operator = tokens[index - 1].text
                val value = resolve(left)
                val useLeft = if (operator == "??") value != null && value !== Undefined else truthy(value)
                val previous = evaluating
                evaluating = previous && !useLeft
                val right = logicAnd()
                evaluating = previous
                left = if (useLeft) value else resolve(right)
            }
            return left
        }

        private fun logicAnd(): Any? {
            var left = equality()
            while (eat("&&")) {
                val value = resolve(left)
                val previous = evaluating
                evaluating = previous && truthy(value)
                val right = equality()
                evaluating = previous
                left = if (previous && truthy(value)) resolve(right) else value
            }
            return left
        }

        private fun equality(): Any? {
            var left = compare()
            while (eat("==", "!=", "===", "!==")) {
                val operator = tokens[index - 1].text
                val a = resolve(left)
                val b = resolve(compare())
                left = if (evaluating) binary(a, operator, b) else Undefined
            }
            return left
        }

        private fun compare(): Any? {
            var left = term()
            while (eat(">", "<", ">=", "<=", "in")) {
                val operator = tokens[index - 1].text
                val a = resolve(left)
                val b = resolve(term())
                left = if (evaluating) binary(a, operator, b) else Undefined
            }
            return left
        }

        private fun term(): Any? {
            var left = factor()
            while (eat("+", "-")) {
                val operator = tokens[index - 1].text
                val a = resolve(left)
                val b = resolve(factor())
                left = if (evaluating) binary(a, operator, b) else Undefined
            }
            return left
        }

        private fun factor(): Any? {
            var left = unary()
            while (eat("*", "/", "%")) {
                val operator = tokens[index - 1].text
                val a = resolve(left)
                val b = resolve(unary())
                left = if (evaluating) binary(a, operator, b) else Undefined
            }
            return left
        }

        // Exponentiation binds more tightly than a leading unary sign.
        // This grammar also keeps exponentiation right-associative and permits
        // a unary expression on the right (for example, 2 ** -2).
        private fun power(): Any? {
            val left = postfix()
            if (eat("**")) {
                val right = unary()
                return if (evaluating) binary(resolve(left), "**", resolve(right)) else Undefined
            }
            return left
        }

        private fun unary(): Any? {
            if (eat("!", "-", "+", "typeof", "++", "--")) {
                val operator = tokens[index - 1].text
                val value = unary()
                val resolved = resolve(value)
                if (!evaluating) return Undefined
                return when (operator) {
                    "!" -> !truthy(resolved)
                    "-" -> -number(resolved)
                    "+" -> number(resolved)
                    "typeof" -> typeOf(resolved)
                    "++", "--" -> updateReference(value, if (operator == "++") 1.0 else -1.0, true)
                    else -> Undefined
                }
            }
            return power()
        }

        private fun postfix(): Any? {
            var value = primary()
            while (true) when {
                eat(".", "?.") -> {
                    val site = index - 1
                    value = PropertyReference(resolve(value), identifier(), site)
                }
                eat("[") -> {
                    val key = string(resolve(expression()))
                    requireToken("]")
                    value = PropertyReference(resolve(value), key, index - 1)
                }
                eat("(") -> {
                    val callSiteId = index - 1
                    val args = mutableListOf<Any?>()
                    if (!at(")")) do {
                        if (eat("...")) {
                            when (val spread = resolve(expression())) {
                                is List<*> -> args.addAll(spread)
                                is String -> spread.forEach { args += it.toString() }
                                is Map<*, *> -> args.addAll(spread.values)
                            }
                        } else args += resolve(expression())
                    } while (eat(","))
                    requireToken(")")
                    value = if (evaluating) callAtSite(resolve(value), args, callSiteId) else Undefined
                }
                eat("++", "--") -> {
                    val operator = tokens[index - 1].text
                    value = if (evaluating) updateReference(value, if (operator == "++") 1.0 else -1.0, false) else Undefined
                }
                else -> return value
            }
        }

        private fun updateReference(reference: Any?, delta: Double, prefix: Boolean): Any? {
            val old = resolve(reference)
            val next = number(old) + delta
            when (reference) {
                is Reference -> environment.set(reference.name, next)
                is PropertyReference -> setPropertyAtSite(reference.target, reference.name, next, reference.site)
            }
            return if (prefix) next else old
        }

        private fun call(function: Any?, arguments: List<Any?>): Any? = when (function) {
            is NativeFunction -> function.invoke(arguments)
            is FunctionValue -> invokeUserFunction(function, arguments)
            else -> throw IllegalStateException("TypeError: value is not callable")
        }

        private data class InlinedCallResult(val inlined: Boolean, val value: Any?)

        // Inline only a warmed, parameter-only numeric return body. The callee identity,
        // argument type signature, and return type are all guarded; any mismatch falls
        // back to the ordinary function path and invalidates this specialization.
        private fun tryInlineCall(entry: CallSiteEntry, arguments: List<Any?>): InlinedCallResult {
            val specialization = entry.function.specializations[entry.argumentSignature]
                ?: return InlinedCallResult(false, Undefined)
            if (specialization.returnTypeChanged) return InlinedCallResult(false, Undefined)

            // Inline parameter-only branch bytecode as well as straight-line
            // expressions. Every condition/result must be independent of the
            // caller's lexical environment; otherwise keep the normal call frame.
            val branch = specialization.branchProgram
            if (branch != null) {
                val programs = branch.arms.flatMap { listOf(it.condition, it.result) } + branch.fallback
                if (programs.any { program -> program.instructions.any { it.opcode == 9 } }) {
                    return InlinedCallResult(false, Undefined)
                }
                specialization.calls++
                entry.inlineHits++
                val selectedArm = branch.arms.firstOrNull {
                    truthy(executeNumericProgram(it.condition, entry.function.closure, arguments))
                }
                val resultProgram = selectedArm?.result ?: branch.fallback
                val result = executeNumericProgram(resultProgram, entry.function.closure, arguments)
                val resultType = typeOf(result)
                val previousType = if (selectedArm == null) branch.fallbackObservedReturnType
                    else selectedArm.observedReturnType
                if (previousType == null) {
                    if (selectedArm == null) branch.fallbackObservedReturnType = resultType
                    else selectedArm.observedReturnType = resultType
                } else if (previousType != resultType) {
                    specialization.returnTypeChanged = true
                    specialization.branchProgram = null
                }
                return InlinedCallResult(true, result)
            }

            val program = specialization.program ?: return InlinedCallResult(false, Undefined)
            if (specialization.expression == null || program.instructions.any { it.opcode == 9 }) {
                return InlinedCallResult(false, Undefined)
            }
            specialization.calls++
            entry.inlineHits++
            val result = executeNumericProgram(program, entry.function.closure, arguments)
            val resultType = typeOf(result)
            val previousType = specialization.observedReturnType
            if (previousType == null) specialization.observedReturnType = resultType
            else if (previousType != resultType) {
                specialization.returnTypeChanged = true
                specialization.program = null
            }
            return InlinedCallResult(true, result)
        }

        private fun callAtSite(function: Any?, arguments: List<Any?>, site: Int): Any? {
            if (function !is FunctionValue) return call(function, arguments)
            val cache = callSiteCaches.getOrPut(site) { CallSiteInlineCache() }
            if (cache.megamorphic) return invokeUserFunction(function, arguments)
            val signature = arguments.joinToString("|") { typeOf(it) }
            val cached = cache.entries.firstOrNull {
                it.function === function && it.argumentSignature == signature
            }
            if (cached != null) {
                // A warmed call site can execute the callee's parameter-only bytecode
                // in the caller's dispatch path, skipping call-frame construction.
                val inlined = tryInlineCall(cached, arguments)
                if (inlined.inlined) return inlined.value
                return invokeUserFunction(cached.function, arguments)
            }
            if (cache.entries.size < 4) {
                cache.entries += CallSiteEntry(function, signature)
            } else {
                cache.entries.clear()
                cache.megamorphic = true
            }
            return invokeUserFunction(function, arguments)
        }

        private fun isArrowParameterList(start: Int): Boolean {
            if (tokens.getOrNull(start)?.text != "(") return false
            var depth = 0
            var cursor = start
            while (cursor < tokens.size) {
                when (tokens[cursor].text) {
                    "(" -> depth++
                    ")" -> {
                        depth--
                        if (depth == 0) return tokens.getOrNull(cursor + 1)?.text == "=>"
                    }
                }
                cursor++
            }
            return false
        }

        private fun captureArrowBody(): String {
            if (eat("{")) return captureBlockBody()
            val start = index
            var parentheses = 0
            var brackets = 0
            var braces = 0
            while (current().kind != 4) {
                val text = current().text
                if (parentheses == 0 && brackets == 0 && braces == 0 &&
                    text in setOf(",", ";", ")", "]", "}")) break
                when (text) {
                    "(" -> parentheses++
                    ")" -> parentheses--
                    "[" -> brackets++
                    "]" -> brackets--
                    "{" -> braces++
                    "}" -> braces--
                }
                index++
            }
            check(index > start) { "SyntaxError: empty arrow function body" }
            return "return " + render(tokens.subList(start, index)) + ";"
        }

        private fun primary(): Any? {
            if (at("(") && isArrowParameterList(index)) {
                requireToken("(")
                val parameters = mutableListOf<String>()
                if (!at(")")) do { parameters += identifier() } while (eat(","))
                requireToken(")")
                requireToken("=>")
                return FunctionValue(parameters, captureArrowBody(), environment)
            }
            if (current().kind == 0 && tokens.getOrNull(index + 1)?.text == "=>") {
                val parameter = identifier()
                requireToken("=>")
                return FunctionValue(listOf(parameter), captureArrowBody(), environment)
            }
            if (eat("(")) {
                val value = expression()
                requireToken(")")
                return value
            }
            if (eat("[")) {
                val array = mutableListOf<Any?>()
                if (!at("]")) do {
                    if (eat("...")) {
                        when (val spread = resolve(expression())) {
                            is List<*> -> array.addAll(spread)
                            is String -> spread.forEach { array += it.toString() }
                            is Map<*, *> -> array.addAll(spread.values)
                        }
                    } else array += resolve(expression())
                } while (eat(",") && !at("]"))
                requireToken("]")
                return array
            }
            if (eat("{")) {
                val objectValue = ShapeTrackedMap<String, Any?>()
                if (!at("}")) {
                    do {
                        if (eat("...")) {
                            when (val spread = resolve(expression())) {
                                is Map<*, *> -> spread.forEach { (key, value) -> if (evaluating) objectValue[string(key)] = value }
                                is List<*> -> spread.forEachIndexed { index, value -> if (evaluating) objectValue[index.toString()] = value }
                                is String -> spread.forEachIndexed { index, value -> if (evaluating) objectValue[index.toString()] = value.toString() }
                            }
                        } else {
                            val keyToken = take()
                            val key = keyToken.text
                            val value = if (eat(":")) resolve(expression()) else resolve(Reference(key))
                            if (evaluating) objectValue[key] = value
                        }
                    } while (eat(",") && !at("}"))
                }
                requireToken("}")
                return objectValue
            }
            if (eat("function")) {
                val name = if (current().kind == 0 && !at("(")) identifier() else null
                val (parameters, body) = functionBody()
                val function = FunctionValue(parameters, body, environment)
                if (name != null && evaluating) environment.values[name] = function
                return function
            }
            val token = take()
            return when (token.kind) {
                0 -> when (token.text) {
                    "true" -> true
                    "false" -> false
                    "null" -> null
                    "undefined" -> Undefined
                    "NaN" -> Double.NaN
                    "Infinity" -> Double.POSITIVE_INFINITY
                    "this" -> environment.values["this"] ?: WindowValue((environment.values["document"] as DocumentValue).document)
                    else -> Reference(token.text)
                }
                1 -> token.text.toDoubleOrNull() ?: Double.NaN
                2 -> token.text
                else -> throw IllegalStateException("SyntaxError: unexpected token " + token.text)
            }
        }
    }

    private fun setProperty(target: Any?, name: String, value: Any?) {
        when (target) {
            is DocumentValue -> if (name == "title") target.document.title = string(value)
            is DomElement -> when (name) {
                "textContent", "innerText" -> target.setTextContent(string(value))
                "innerHTML" -> target.setInnerHTML(string(value))
                "id", "className" -> target.setAttribute(if (name == "className") "class" else name, string(value))
                "value", "name", "type", "href", "src", "alt", "title", "placeholder" -> target.setAttribute(name, string(value))
                "checked", "selected", "disabled", "multiple", "required" -> if (truthy(value)) target.setAttribute(name, "") else target.removeAttribute(name)
                else -> target.setAttribute(name, string(value))
            }
            is StyleValue -> updateStyle(target.element, name, string(value))
            is ClassListValue -> if (name == "value") target.element.setAttribute("class", string(value))
            is MutableMap<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                (target as MutableMap<String, Any?>)[name] = value
            }
            is MutableList<*> -> {
                val index = name.toIntOrNull()
                if (index != null && index >= 0) {
                    @Suppress("UNCHECKED_CAST")
                    val list = target as MutableList<Any?>
                    while (list.size <= index) list.add(Undefined)
                    list[index] = value
                }
            }
        }
    }
}
