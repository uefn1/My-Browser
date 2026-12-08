#include <jni.h>
#include <android/log.h>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <list>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>
#include <sys/mman.h>
#include <unistd.h>

namespace {
struct CompiledCode {
    void* memory = MAP_FAILED;
    size_t allocation = 0;
    std::vector<jdouble> constants;
    using Entry = double (*)(const double*, const double*);
    Entry entry = nullptr;
    ~CompiledCode() {
        if (memory != MAP_FAILED) munmap(memory, allocation);
    }
};

std::mutex cacheMutex;
std::unordered_map<std::string, std::shared_ptr<CompiledCode>> codeCache;
std::list<std::string> cacheOrder;
constexpr size_t kMaxCachedPrograms = 128;

#if defined(__aarch64__)
uint32_t ldrD(unsigned rt, unsigned rn, unsigned index) {
    return 0xFD400000u | ((index & 0xFFFu) << 10) | ((rn & 31u) << 5) | (rt & 31u);
}
uint32_t strD(unsigned rt, unsigned rn, unsigned index) {
    return 0xFD000000u | ((index & 0xFFFu) << 10) | ((rn & 31u) << 5) | (rt & 31u);
}
uint32_t fpBinary(uint32_t base, unsigned rd, unsigned rn, unsigned rm) {
    return base | ((rm & 31u) << 16) | ((rn & 31u) << 5) | (rd & 31u);
}
uint32_t fcmpD(unsigned rn, unsigned rm) {
    return 0x1E602000u | ((rm & 31u) << 16) | ((rn & 31u) << 5);
}
uint32_t fcmpDZero(unsigned rn) {
    return 0x1E602008u | ((rn & 31u) << 5);
}
uint32_t orrW(unsigned rd, unsigned rn, unsigned rm) {
    return 0x2A000000u | ((rm & 31u) << 16) | ((rn & 31u) << 5) | (rd & 31u);
}
uint32_t csetW(unsigned rd, unsigned condition) {
    const unsigned inverseCondition = (condition ^ 1u) & 15u;
    return 0x1A800400u | (31u << 16) | (inverseCondition << 12) |
           (31u << 5) | (rd & 31u);
}
uint32_t andW(unsigned rd, unsigned rn, unsigned rm) {
    return 0x0A000000u | ((rm & 31u) << 16) | ((rn & 31u) << 5) | (rd & 31u);
}
uint32_t cmpWZero(unsigned rn) {
    return 0x7100001Fu | ((rn & 31u) << 5);
}
uint32_t fcselD(unsigned rd, unsigned rn, unsigned rm, unsigned condition) {
    return 0x1E600C00u | ((rm & 31u) << 16) | ((condition & 15u) << 12) |
           ((rn & 31u) << 5) | (rd & 31u);
}
uint32_t ucvtfDFromW(unsigned rd, unsigned rn) {
    return 0x1E230000u | ((rn & 31u) << 5) | (rd & 31u);
}
uint32_t strXSp(unsigned rt, unsigned byteOffset) {
    return 0xF90003E0u | (((byteOffset / 8u) & 0xFFFu) << 10) | (rt & 31u);
}
uint32_t ldrXSp(unsigned rt, unsigned byteOffset) {
    return 0xF94003E0u | (((byteOffset / 8u) & 0xFFFu) << 10) | (rt & 31u);
}
uint32_t movX(unsigned rd, unsigned rn) {
    return 0xAA0003E0u | ((rn & 31u) << 16) | (rd & 31u);
}
uint32_t subSp(unsigned bytes) {
    return 0xD10003FFu | ((bytes & 0xFFFu) << 10);
}
uint32_t addSp(unsigned bytes) {
    return 0x910003FFu | ((bytes & 0xFFFu) << 10);
}
void emitMovAddress(std::vector<uint32_t>& words, unsigned rd, uintptr_t address) {
    words.push_back(0xD2800000u | (static_cast<uint32_t>(address & 0xFFFFu) << 5) | rd);
    words.push_back(0xF2A00000u | (static_cast<uint32_t>((address >> 16) & 0xFFFFu) << 5) | rd);
    words.push_back(0xF2C00000u | (static_cast<uint32_t>((address >> 32) & 0xFFFFu) << 5) | rd);
    words.push_back(0xF2E00000u | (static_cast<uint32_t>((address >> 48) & 0xFFFFu) << 5) | rd);
}

struct NativeInstruction {
    jint opcode = 0;
    jint operand = 0;
    jdouble constant = 0.0;
};
struct NativeExpression {
    bool isConstant = false;
    jdouble constant = 0.0;
    std::vector<NativeInstruction> instructions;
};

bool numericTruthy(jdouble value) {
    return value != 0.0 && !std::isnan(value);
}

bool foldUnary(jint opcode, jdouble input, jdouble& output) {
    switch (opcode) {
        case 1: output = -input; return true;
        case 8: output = input; return true;
        case 18: output = numericTruthy(input) ? 0.0 : 1.0; return true;
        default: return false;
    }
}

bool foldBinary(jint opcode, jdouble left, jdouble right, jdouble& output) {
    switch (opcode) {
        case 2: output = left + right; return true;
        case 3: output = left - right; return true;
        case 4: output = left * right; return true;
        case 5: output = left / right; return true;
        case 6: output = std::fmod(left, right); return true;
        case 7: output = std::pow(left, right); return true;
        case 10: case 11: output = left == right ? 1.0 : 0.0; return true;
        case 12: case 13: output = left != right ? 1.0 : 0.0; return true;
        case 14: output = left > right ? 1.0 : 0.0; return true;
        case 15: output = left < right ? 1.0 : 0.0; return true;
        case 16: output = left >= right ? 1.0 : 0.0; return true;
        case 17: output = left <= right ? 1.0 : 0.0; return true;
        case 19: output = numericTruthy(left) ? right : left; return true;
        case 20: output = numericTruthy(left) ? left : right; return true;
        default: return false;
    }
}

// A conservative postfix optimizer. It folds only literal-only subtrees;
// expressions containing parameters retain their original evaluation order.
bool optimizeNativeProgram(
    const std::vector<jint>& opcodes,
    const std::vector<jint>& operands,
    const std::vector<jdouble>& constants,
    std::vector<jint>& optimizedOpcodes,
    std::vector<jint>& optimizedOperands,
    std::vector<jdouble>& optimizedConstants) {
    if (opcodes.empty() || opcodes.size() != operands.size()) return false;
    std::vector<NativeExpression> stack;
    stack.reserve(opcodes.size());

    for (size_t index = 0; index < opcodes.size(); ++index) {
        const jint opcode = opcodes[index];
        const jint operand = operands[index];
        if (opcode == 0) {
            if (operand < 0 || static_cast<size_t>(operand) >= constants.size()) return false;
            NativeExpression value;
            value.isConstant = true;
            value.constant = constants[static_cast<size_t>(operand)];
            stack.push_back(std::move(value));
            continue;
        }
        if (opcode == 21) {
            if (operand < 0 || operand > 4095) return false;
            NativeExpression value;
            value.instructions.push_back({21, operand, 0.0});
            stack.push_back(std::move(value));
            continue;
        }
        if (opcode == 1 || opcode == 8 || opcode == 18) {
            if (stack.empty()) return false;
            NativeExpression value = std::move(stack.back());
            stack.pop_back();
            if (value.isConstant) {
                jdouble folded = 0.0;
                if (!foldUnary(opcode, value.constant, folded)) return false;
                value.constant = folded;
            } else {
                value.instructions.push_back({opcode, 0, 0.0});
            }
            stack.push_back(std::move(value));
            continue;
        }
        if ((opcode >= 2 && opcode <= 7) || (opcode >= 10 && opcode <= 17) ||
            opcode == 19 || opcode == 20) {
            if (stack.size() < 2) return false;
            NativeExpression right = std::move(stack.back());
            stack.pop_back();
            NativeExpression left = std::move(stack.back());
            stack.pop_back();
            NativeExpression value;
            if (left.isConstant && right.isConstant) {
                jdouble folded = 0.0;
                if (!foldBinary(opcode, left.constant, right.constant, folded)) return false;
                value.isConstant = true;
                value.constant = folded;
            } else {
                value.instructions.reserve(left.instructions.size() + right.instructions.size() + 2);
                if (left.isConstant) value.instructions.push_back({0, 0, left.constant});
                else value.instructions.insert(value.instructions.end(),
                    left.instructions.begin(), left.instructions.end());
                if (right.isConstant) value.instructions.push_back({0, 0, right.constant});
                else value.instructions.insert(value.instructions.end(),
                    right.instructions.begin(), right.instructions.end());
                value.instructions.push_back({opcode, 0, 0.0});
            }
            stack.push_back(std::move(value));
            continue;
        }
        return false;
    }
    if (stack.size() != 1) return false;
    const NativeExpression& result = stack.back();
    optimizedOpcodes.clear();
    optimizedOperands.clear();
    optimizedConstants.clear();
    auto emitConstant = [&](jdouble value) -> bool {
        if (optimizedConstants.size() > 4095u) return false;
        const jint constantIndex = static_cast<jint>(optimizedConstants.size());
        optimizedConstants.push_back(value);
        optimizedOpcodes.push_back(0);
        optimizedOperands.push_back(constantIndex);
        return true;
    };
    if (result.isConstant) {
        if (!emitConstant(result.constant)) return false;
    } else {
        for (const NativeInstruction& instruction : result.instructions) {
            if (instruction.opcode == 0) {
                if (!emitConstant(instruction.constant)) return false;
            } else {
                optimizedOpcodes.push_back(instruction.opcode);
                optimizedOperands.push_back(instruction.operand);
            }
        }
    }
    return !optimizedOpcodes.empty() && optimizedOpcodes.size() == optimizedOperands.size();
}

std::shared_ptr<CompiledCode> compileProgram(
    const std::vector<jint>& opcodes,
    const std::vector<jint>& operands,
    const std::vector<jdouble>& constants,
    jint stackCapacity) {
    if (opcodes.empty() || opcodes.size() != operands.size() ||
        stackCapacity < 1 || stackCapacity > 256) return nullptr;
    std::vector<jint> optimizedOpcodes;
    std::vector<jint> optimizedOperands;
    std::vector<jdouble> optimizedConstants;
    if (!optimizeNativeProgram(opcodes, operands, constants,
            optimizedOpcodes, optimizedOperands, optimizedConstants)) return nullptr;
    const std::vector<jint>& codeOpcodes = optimizedOpcodes;
    const std::vector<jint>& codeOperands = optimizedOperands;
    const std::vector<jdouble>& codeConstants = optimizedConstants;
    const unsigned savedRegisterOffset = static_cast<unsigned>(stackCapacity) * 8u;
    const unsigned frameBytes = (savedRegisterOffset + 24u + 15u) & ~15u;
    if (frameBytes > 4095u) return nullptr;

    std::vector<uint32_t> words;
    words.reserve(codeOpcodes.size() * 8u + 16u);
    words.push_back(subSp(frameBytes));
    words.push_back(strXSp(19, savedRegisterOffset));
    words.push_back(strXSp(20, savedRegisterOffset + 8u));
    words.push_back(strXSp(30, savedRegisterOffset + 16u)); // BLR overwrites the link register
    words.push_back(movX(19, 0));
    words.push_back(movX(20, 1));

    int depth = 0;
    auto loadSlot = [&words](unsigned slot, unsigned reg) {
        words.push_back(ldrD(reg, 31, slot));
    };
    auto storeSlot = [&words](unsigned slot, unsigned reg) {
        words.push_back(strD(reg, 31, slot));
    };

    for (size_t i = 0; i < codeOpcodes.size(); ++i) {
        const int op = codeOpcodes[i];
        const int operand = codeOperands[i];
        if (op == 0 || op == 21) {
            if (depth >= stackCapacity || operand < 0 || operand > 4095) return nullptr;
            if (op == 0 && static_cast<size_t>(operand) >= codeConstants.size()) return nullptr;
            words.push_back(ldrD(0, op == 0 ? 19u : 20u, static_cast<unsigned>(operand)));
            storeSlot(static_cast<unsigned>(depth), 0);
            ++depth;
        } else if (op == 1 || op == 8) {
            if (depth < 1) return nullptr;
            if (op == 1) {
                loadSlot(static_cast<unsigned>(depth - 1), 0);
                words.push_back(0x1E614000u);
                storeSlot(static_cast<unsigned>(depth - 1), 0);
            }
        } else if (op >= 2 && op <= 7) {
            if (depth < 2) return nullptr;
            loadSlot(static_cast<unsigned>(depth - 2), 0);
            loadSlot(static_cast<unsigned>(depth - 1), 1);
            if (op <= 5) {
                uint32_t base = 0;
                switch (op) {
                    case 2: base = 0x1E602800u; break;
                    case 3: base = 0x1E603800u; break;
                    case 4: base = 0x1E600800u; break;
                    case 5: base = 0x1E601800u; break;
                }
                words.push_back(fpBinary(base, 0, 0, 1));
            } else {
                uintptr_t helper = 0;
                if (op == 6) {
                    using Helper = double (*)(double, double);
                    helper = reinterpret_cast<uintptr_t>(static_cast<Helper>(&std::fmod));
                } else {
                    using Helper = double (*)(double, double);
                    helper = reinterpret_cast<uintptr_t>(static_cast<Helper>(&std::pow));
                }
                emitMovAddress(words, 16, helper);
                words.push_back(0xD63F0200u);
            }
            storeSlot(static_cast<unsigned>(depth - 2), 0);
            --depth;
        } else if (op == 18) {
            if (depth < 1) return nullptr;
            loadSlot(static_cast<unsigned>(depth - 1), 0);
            words.push_back(fcmpDZero(0));
            words.push_back(csetW(9, 0));
            words.push_back(csetW(10, 6));
            words.push_back(orrW(9, 9, 10));
            words.push_back(ucvtfDFromW(0, 9));
            storeSlot(static_cast<unsigned>(depth - 1), 0);
        } else if (op >= 10 && op <= 17) {
            if (depth < 2) return nullptr;
            loadSlot(static_cast<unsigned>(depth - 2), 0);
            loadSlot(static_cast<unsigned>(depth - 1), 1);
            unsigned condition = 0;
            switch (op) {
                case 10: case 11: condition = 0; break;  // == and ===
                case 12: case 13: condition = 1; break;  // != and !== (true for NaN)
                case 14: condition = 12; break;          // >
                case 15: condition = 4; break;           // <
                case 16: condition = 10; break;          // >=
                case 17: condition = 9; break;           // <=
                default: return nullptr;
            }
            words.push_back(fcmpD(0, 1));
            words.push_back(csetW(9, condition));
            words.push_back(ucvtfDFromW(0, 9));
            storeSlot(static_cast<unsigned>(depth - 2), 0);
            --depth;
        } else if (op == 19 || op == 20) {
            // Numeric-only && and || preserve JavaScript's operand-returning
            // semantics. This tier has no side-effecting subexpressions.
            if (depth < 2) return nullptr;
            loadSlot(static_cast<unsigned>(depth - 2), 0);
            loadSlot(static_cast<unsigned>(depth - 1), 1);
            words.push_back(fcmpDZero(0));
            words.push_back(csetW(9, 1));  // NE: non-zero (NaN filtered by VC)
            words.push_back(csetW(10, 7)); // VC: ordered, therefore not NaN
            words.push_back(andW(9, 9, 10));
            words.push_back(cmpWZero(9));
            words.push_back(fcselD(0, op == 19 ? 1u : 0u, op == 19 ? 0u : 1u, 1));
            storeSlot(static_cast<unsigned>(depth - 2), 0);
            --depth;
        } else {
            return nullptr;
        }
        if (depth < 0 || depth > stackCapacity) return nullptr;
    }
    if (depth != 1 || words.size() > 16380u) return nullptr;
    loadSlot(0, 0);
    words.push_back(ldrXSp(19, savedRegisterOffset));
    words.push_back(ldrXSp(20, savedRegisterOffset + 8u));
    words.push_back(ldrXSp(30, savedRegisterOffset + 16u));
    words.push_back(addSp(frameBytes));
    words.push_back(0xD65F03C0u);

    const long pageSize = sysconf(_SC_PAGESIZE);
    if (pageSize <= 0) return nullptr;
    const size_t bytes = words.size() * sizeof(uint32_t);
    const size_t allocation = ((bytes + static_cast<size_t>(pageSize) - 1) /
                               static_cast<size_t>(pageSize)) * static_cast<size_t>(pageSize);
    void* memory = mmap(nullptr, allocation, PROT_READ | PROT_WRITE,
                        MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (memory == MAP_FAILED) return nullptr;
    std::memcpy(memory, words.data(), bytes);
    __builtin___clear_cache(static_cast<char*>(memory), static_cast<char*>(memory) + bytes);
    if (mprotect(memory, allocation, PROT_READ | PROT_EXEC) != 0) {
        munmap(memory, allocation);
        return nullptr;
    }
    auto result = std::make_shared<CompiledCode>();
    result->memory = memory;
    result->allocation = allocation;
    result->constants = codeConstants;
    result->entry = reinterpret_cast<CompiledCode::Entry>(memory);
    return result;
}
#endif

std::string makeKey(const std::vector<jint>& opcodes,
                    const std::vector<jint>& operands,
                    const std::vector<jdouble>& constants, jint stackCapacity) {
    std::string key;
    auto append = [&key](const void* data, size_t size) {
        key.append(static_cast<const char*>(data), size);
    };
    const uint32_t opSize = static_cast<uint32_t>(opcodes.size());
    const uint32_t constSize = static_cast<uint32_t>(constants.size());
    append(&stackCapacity, sizeof(stackCapacity));
    append(&opSize, sizeof(opSize));
    append(&constSize, sizeof(constSize));
    if (!opcodes.empty()) append(opcodes.data(), opcodes.size() * sizeof(jint));
    if (!operands.empty()) append(operands.data(), operands.size() * sizeof(jint));
    if (!constants.empty()) append(constants.data(), constants.size() * sizeof(jdouble));
    return key;
}

std::shared_ptr<CompiledCode> getOrCompile(
    const std::vector<jint>& opcodes,
    const std::vector<jint>& operands,
    const std::vector<jdouble>& constants, jint stackCapacity) {
#if defined(__aarch64__)
    const std::string key = makeKey(opcodes, operands, constants, stackCapacity);
    std::lock_guard<std::mutex> lock(cacheMutex);
    auto found = codeCache.find(key);
    if (found != codeCache.end()) {
        cacheOrder.remove(key);
        cacheOrder.push_front(key);
        return found->second;
    }
    auto compiled = compileProgram(opcodes, operands, constants, stackCapacity);
    if (!compiled) return nullptr;
    codeCache.emplace(key, compiled);
    cacheOrder.push_front(key);
    while (codeCache.size() > kMaxCachedPrograms) {
        const std::string oldest = cacheOrder.back();
        cacheOrder.pop_back();
        codeCache.erase(oldest);
    }
    return compiled;
#else
    (void)opcodes; (void)operands; (void)constants; (void)stackCapacity;
    return nullptr;
#endif
}
} // namespace

extern "C" JNIEXPORT jdouble JNICALL
Java_com_uefn_mybrowser_BrowserScriptEngine_00024BrowserNativeJit_nativeRun(
    JNIEnv* env, jclass,
    jintArray opcodeArray, jintArray operandArray,
    jdoubleArray constantArray, jdoubleArray argumentArray, jint stackCapacity) {
#if defined(__aarch64__)
    if (!opcodeArray || !operandArray || !constantArray || !argumentArray) return NAN;
    const jsize count = env->GetArrayLength(opcodeArray);
    if (count <= 0 || env->GetArrayLength(operandArray) != count) return NAN;
    const jsize constantCount = env->GetArrayLength(constantArray);
    const jsize argumentCount = env->GetArrayLength(argumentArray);
    std::vector<jint> opcodes(static_cast<size_t>(count));
    std::vector<jint> operands(static_cast<size_t>(count));
    std::vector<jdouble> constants(static_cast<size_t>(constantCount));
    std::vector<jdouble> arguments(static_cast<size_t>(argumentCount));
    env->GetIntArrayRegion(opcodeArray, 0, count, opcodes.data());
    env->GetIntArrayRegion(operandArray, 0, count, operands.data());
    if (constantCount) env->GetDoubleArrayRegion(constantArray, 0, constantCount, constants.data());
    if (argumentCount) env->GetDoubleArrayRegion(argumentArray, 0, argumentCount, arguments.data());
    if (env->ExceptionCheck()) return NAN;
    auto code = getOrCompile(opcodes, operands, constants, stackCapacity);
    if (!code || !code->entry) return NAN;
    return code->entry(code->constants.empty() ? nullptr : code->constants.data(),
                       arguments.empty() ? nullptr : arguments.data());
#else
    (void)env; (void)opcodeArray; (void)operandArray; (void)constantArray; (void)argumentArray; (void)stackCapacity;
    return NAN;
#endif
}
