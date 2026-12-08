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
    // LDR D{rt}, [X{rn}, #(index * 8)]
    return 0xFD400000u | ((index & 0xFFFu) << 10) | ((rn & 31u) << 5) | (rt & 31u);
}
uint32_t fpBinary(uint32_t base, unsigned rd, unsigned rn, unsigned rm) {
    return base | ((rm & 31u) << 16) | ((rn & 31u) << 5) | (rd & 31u);
}
uint32_t fmovD(unsigned rd, unsigned rn) {
    return 0x1E604000u | ((rn & 31u) << 5) | (rd & 31u);
}
uint32_t fnegD(unsigned rd, unsigned rn) {
    return 0x1E614000u | ((rn & 31u) << 5) | (rd & 31u);
}
uint32_t fcmpD(unsigned rn, unsigned rm) {
    return 0x1E602000u | ((rm & 31u) << 16) | ((rn & 31u) << 5);
}
uint32_t fcmpDZero(unsigned rn) {
    // FCMP Dn, #0.0; unordered is handled separately for JavaScript NaN falsiness.
    return 0x1E602008u | ((rn & 31u) << 5);
}
uint32_t orrW(unsigned rd, unsigned rn, unsigned rm) {
    return 0x2A000000u | ((rm & 31u) << 16) | ((rn & 31u) << 5) | (rd & 31u);
}
uint32_t csetW(unsigned rd, unsigned condition) {
    // CSET is CSINC Wd, WZR, WZR, invert(condition). ARM condition
    // codes are paired, so toggling bit 0 selects the inverse condition.
    const unsigned inverseCondition = (condition ^ 1u) & 15u;
    return 0x1A800400u | (31u << 16) | (inverseCondition << 12) |
           (31u << 5) | (rd & 31u);
}
uint32_t ucvtfDFromW(unsigned rd, unsigned rn) {
    return 0x1E230000u | ((rn & 31u) << 5) | (rd & 31u);
}

void emitMovAddress(std::vector<uint32_t>& words, unsigned rd, uintptr_t address) {
    // MOVZ followed by three MOVK instructions materializes a full 64-bit
    // process-local helper address without relying on a literal pool.
    words.push_back(0xD2800000u | (static_cast<uint32_t>(address & 0xFFFFu) << 5) | rd);
    words.push_back(0xF2A00000u | (static_cast<uint32_t>((address >> 16) & 0xFFFFu) << 5) | rd);
    words.push_back(0xF2C00000u | (static_cast<uint32_t>((address >> 32) & 0xFFFFu) << 5) | rd);
    words.push_back(0xF2E00000u | (static_cast<uint32_t>((address >> 48) & 0xFFFFu) << 5) | rd);
}

std::shared_ptr<CompiledCode> compileProgram(
    const std::vector<jint>& opcodes,
    const std::vector<jint>& operands,
    const std::vector<jdouble>& constants) {
    if (opcodes.empty() || opcodes.size() != operands.size()) return nullptr;
    std::vector<uint32_t> words;
    words.reserve(opcodes.size() + 1);
    int depth = 0;
    for (size_t i = 0; i < opcodes.size(); ++i) {
        const int op = opcodes[i];
        const int operand = operands[i];
        if (op == 0 || op == 21) {
            if (depth >= 8 || operand < 0 || operand > 4095) return nullptr;
            if (op == 0 && static_cast<size_t>(operand) >= constants.size()) return nullptr;
            words.push_back(ldrD(static_cast<unsigned>(depth), op == 0 ? 0u : 1u, static_cast<unsigned>(operand)));
            ++depth;
        } else if (op == 1 || op == 8) {
            if (depth < 1) return nullptr;
            // Unary plus is an identity operation for this numeric-only tier.
            if (op == 1) {
                words.push_back(fnegD(static_cast<unsigned>(depth - 1), static_cast<unsigned>(depth - 1)));
            }
        } else if (op >= 2 && op <= 7) {
            if (depth < 2) return nullptr;
            const unsigned left = static_cast<unsigned>(depth - 2);
            const unsigned right = static_cast<unsigned>(depth - 1);
            if (op <= 5) {
                uint32_t base = 0;
                switch (op) {
                    case 2: base = 0x1E602800u; break; // FADD Dd, Dn, Dm
                    case 3: base = 0x1E603800u; break; // FSUB
                    case 4: base = 0x1E600800u; break; // FMUL
                    case 5: base = 0x1E601800u; break; // FDIV
                }
                words.push_back(fpBinary(base, left, left, right));
            } else {
                // fmod/pow follow the platform's IEEE-754 math implementation.
                // Restrict helper calls to a two-value stack: AAPCS64 permits
                // the callee to clobber D0-D7, so no other live stack values
                // may be held in caller-saved FP registers across the call.
                if (depth != 2) return nullptr;
                uintptr_t helper = 0;
                if (op == 6) {
                    using Helper = double (*)(double, double);
                    helper = reinterpret_cast<uintptr_t>(static_cast<Helper>(&std::fmod));
                } else {
                    using Helper = double (*)(double, double);
                    helper = reinterpret_cast<uintptr_t>(static_cast<Helper>(&std::pow));
                }
                emitMovAddress(words, 16, helper);
                words.push_back(0xD63F0200u); // BLR X16; result is returned in D0
            }
            --depth;
        } else if (op == 18) {
            if (depth < 1) return nullptr;
            const unsigned value = static_cast<unsigned>(depth - 1);
            // !Number is true for +0, -0 and NaN. FCMP sets VS for unordered NaN.
            words.push_back(fcmpDZero(value));
            words.push_back(csetW(9, 0));  // EQ: either signed zero
            words.push_back(csetW(10, 6)); // VS: unordered (NaN)
            words.push_back(orrW(9, 9, 10));
            words.push_back(ucvtfDFromW(value, 9));
        } else if (op >= 10 && op <= 17) {
            if (depth < 2) return nullptr;
            const unsigned left = static_cast<unsigned>(depth - 2);
            const unsigned right = static_cast<unsigned>(depth - 1);
            unsigned condition = 0;
            bool reverse = false;
            switch (op) {
                case 10: case 11: condition = 0; break;  // EQ
                case 12: case 13: condition = 1; break;  // NE (also true for unordered/NaN)
                case 14: condition = 12; break;          // GT
                case 15: condition = 12; reverse = true; break; // LT = reversed GT
                case 16: condition = 10; break;          // GE
                case 17: condition = 10; reverse = true; break; // LE = reversed GE
                default: return nullptr;
            }
            words.push_back(fcmpD(reverse ? right : left, reverse ? left : right));
            words.push_back(csetW(9, condition));
            words.push_back(ucvtfDFromW(left, 9));
            --depth;
        } else {
            return nullptr;
        }
    }
    if (depth != 1) return nullptr;
    if (words.empty()) return nullptr;
    if (words.size() > 4095) return nullptr;
    if (words[0] != 0 && depth == 1) {
        // D0 is the ABI return register; move the result when needed.
    }
    words.push_back(0xD65F03C0u); // RET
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
    result->entry = reinterpret_cast<CompiledCode::Entry>(memory);
    return result;
}
#endif

std::string makeKey(const std::vector<jint>& opcodes,
                    const std::vector<jint>& operands,
                    const std::vector<jdouble>& constants) {
    std::string key;
    auto append = [&key](const void* data, size_t size) {
        key.append(static_cast<const char*>(data), size);
    };
    const uint32_t opSize = static_cast<uint32_t>(opcodes.size());
    const uint32_t constSize = static_cast<uint32_t>(constants.size());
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
    const std::string key = makeKey(opcodes, operands, constants);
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
    return code->entry(constants.empty() ? nullptr : constants.data(),
                       arguments.empty() ? nullptr : arguments.data());
#else
    (void)env; (void)opcodeArray; (void)operandArray; (void)constantArray; (void)argumentArray; (void)stackCapacity;
    return NAN;
#endif
}
