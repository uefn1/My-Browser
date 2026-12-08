#include <jni.h>
#ifdef MYBROWSER_WITH_V8
#include <libplatform/libplatform.h>
#include <v8.h>
#include <memory>
#include <mutex>
#include <string>
namespace {
std::once_flag g_once;
std::unique_ptr<v8::Platform> g_platform;
v8::Isolate* g_isolate = nullptr;
std::mutex g_mutex;
std::string g_error;
bool EnsureV8() {
  std::call_once(g_once, [] {
    g_platform = v8::platform::NewDefaultPlatform();
    v8::V8::InitializePlatform(g_platform.get());
    if (!v8::V8::Initialize()) { g_error = "V8 initialization failed"; return; }
    v8::Isolate::CreateParams params;
    params.array_buffer_allocator = v8::ArrayBuffer::Allocator::NewDefaultAllocator();
    g_isolate = v8::Isolate::New(params);
    if (!g_isolate) { delete params.array_buffer_allocator; g_error = "V8 isolate creation failed"; }
  });
  return g_isolate != nullptr;
}
jstring JavaString(JNIEnv* env, const std::string& value) { return env->NewStringUTF(value.c_str()); }
}
extern "C" JNIEXPORT jboolean JNICALL Java_com_uefn_mybrowser_V8Runtime_nativeIsAvailable(JNIEnv*, jclass) { return EnsureV8() ? JNI_TRUE : JNI_FALSE; }
extern "C" JNIEXPORT jstring JNICALL Java_com_uefn_mybrowser_V8Runtime_nativeVersion(JNIEnv* env, jclass) { return EnsureV8() ? JavaString(env, v8::V8::GetVersion()) : JavaString(env, g_error); }
extern "C" JNIEXPORT jstring JNICALL Java_com_uefn_mybrowser_V8Runtime_nativeEvaluate(JNIEnv* env, jclass, jstring source) {
  if (!source) return JavaString(env, "TypeError: source is null");
  if (!EnsureV8()) return JavaString(env, "V8Unavailable: " + g_error);
  const char* chars = env->GetStringUTFChars(source, nullptr);
  if (!chars) return nullptr;
  const std::string input(chars);
  env->ReleaseStringUTFChars(source, chars);
  std::lock_guard<std::mutex> lock(g_mutex);
  v8::Isolate::Scope isolate_scope(g_isolate);
  v8::HandleScope handles(g_isolate);
  auto context = v8::Context::New(g_isolate);
  v8::Context::Scope context_scope(context);
  v8::TryCatch catcher(g_isolate);
  v8::Local<v8::String> source_text;
  if (!v8::String::NewFromUtf8(g_isolate, input.c_str(), v8::NewStringType::kNormal).ToLocal(&source_text))
    return JavaString(env, "SyntaxError: unable to allocate script source");
  v8::Local<v8::Script> script;
  if (!v8::Script::Compile(context, source_text).ToLocal(&script)) {
    v8::String::Utf8Value error(g_isolate, catcher.Exception());
    return JavaString(env, *error ? *error : "SyntaxError");
  }
  v8::Local<v8::Value> result;
  if (!script->Run(context).ToLocal(&result)) {
    v8::String::Utf8Value error(g_isolate, catcher.Exception());
    return JavaString(env, *error ? *error : "Error");
  }
  v8::String::Utf8Value output(g_isolate, result);
  return JavaString(env, *output ? *output : "");
}
#else
extern "C" JNIEXPORT jboolean JNICALL Java_com_uefn_mybrowser_V8Runtime_nativeIsAvailable(JNIEnv*, jclass) { return JNI_FALSE; }
extern "C" JNIEXPORT jstring JNICALL Java_com_uefn_mybrowser_V8Runtime_nativeVersion(JNIEnv* env, jclass) { return env->NewStringUTF("V8 library not bundled"); }
extern "C" JNIEXPORT jstring JNICALL Java_com_uefn_mybrowser_V8Runtime_nativeEvaluate(JNIEnv* env, jclass, jstring) { return env->NewStringUTF("V8Unavailable: build the Android V8 library first"); }
#endif
