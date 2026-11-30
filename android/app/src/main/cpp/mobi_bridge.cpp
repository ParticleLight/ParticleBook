/** @file mobi_bridge.cpp
 *
 *  pbmobi::MobiDocument 的 JNI 搬运层。这里不做任何解析决策：路径用 UTF-8 字节收进来、
 *  结果按字节数组搬出去，失败码原样交给 Kotlin 映射成人话。
 *
 *  为什么路径收 ByteArray 而不是 String：JNI 的 GetStringUTFChars 给的是 modified UTF-8，
 *  含 emoji 等增补平面字符的文件名会变成代理对编码，bionic 的 fopen 找不到文件。
 *  Kotlin 侧直接传 File.path 的 UTF-8 字节即可，路径里有什么字符都不影响。
 *
 *  为什么文本按 byte[] 出去而不是 jstring：NewStringUTF 同样吃 modified UTF-8，
 *  MOBI 正文里出现 U+0000 或增补平面字符时会被静默改写；字节交给 Kotlin 解码还能在单测里覆盖。
 */
#include <jni.h>

#include <cstdint>
#include <cstring>
#include <mutex>
#include <unordered_set>
#include <vector>

#include "mobi_document.h"

namespace {

using pbmobi::MobiDocument;

/** 活句柄登记表：句柄就是裸指针，close 之后那个地址可能马上被另一本文档复用。 */
std::mutex gHandleMutex;
std::unordered_set<const MobiDocument*> gLiveHandles;

const MobiDocument* documentOf(jlong handle) {
    return reinterpret_cast<const MobiDocument*>(static_cast<intptr_t>(handle));
}

jlong handleOf(const MobiDocument* document) {
    return static_cast<jlong>(reinterpret_cast<intptr_t>(document));
}

void registerHandle(const MobiDocument* document) {
    std::lock_guard<std::mutex> guard(gHandleMutex);
    gLiveHandles.insert(document);
}

/** 注销：只有真正登记过的那一次 close 返回 true，重复 close 变成空操作。 */
bool unregisterHandle(const MobiDocument* document) {
    std::lock_guard<std::mutex> guard(gHandleMutex);
    return gLiveHandles.erase(document) > 0;
}

/**
 * 句柄 → 文档指针；没登记过的一律按无效句柄处理。
 *
 * 不查表就会踩到 use-after-free：本机 JNI 探针在 close 之后再调 flavor 拿到 0xDDDDDDDD，
 * 正是 MSVC 调试堆的已释放填充值——在设备上就是随机读，运气不好直接崩。
 * 表只保证「登记过的才是活的」，不承诺并发安全：Kotlin 侧对同一个句柄是单线程顺序调用的。
 */
const MobiDocument* liveDocument(jlong handle) {
    const MobiDocument* candidate = documentOf(handle);
    if (candidate == nullptr) {
        return nullptr;
    }
    std::lock_guard<std::mutex> guard(gHandleMutex);
    return gLiveHandles.count(candidate) > 0 ? candidate : nullptr;
}

/** 把 C++ 的字节区间搬成 Java byte[]；空区间返回长度为 0 的数组，指针为空返回 nullptr。 */
jbyteArray toByteArray(JNIEnv* env, const unsigned char* data, size_t size) {
    if (data == nullptr) {
        return nullptr;
    }
    if (size > static_cast<size_t>(0x7fffffff)) {
        return nullptr;
    }
    jbyteArray array = env->NewByteArray(static_cast<jsize>(size));
    if (array == nullptr) {
        return nullptr;
    }
    if (size > 0) {
        env->SetByteArrayRegion(array, 0, static_cast<jsize>(size),
                                reinterpret_cast<const jbyte*>(data));
    }
    return array;
}

jbyteArray toByteArray(JNIEnv* env, const std::string& text) {
    return toByteArray(env, reinterpret_cast<const unsigned char*>(text.data()), text.size());
}

/** 把结果码写回调用方传进来的 int[1]；数组缺失时静默跳过，不让诊断信息拖垮主流程。 */
void writeStatus(JNIEnv* env, jintArray status, int code) {
    if (status == nullptr || env->GetArrayLength(status) < 1) {
        return;
    }
    jint value = static_cast<jint>(code);
    env->SetIntArrayRegion(status, 0, 1, &value);
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_app_particlebook_android_reader_mobi_MobiNative_open(JNIEnv* env, jobject /*thiz*/,
                                                          jbyteArray path, jlong maxTextBytes,
                                                          jlong maxPartBytes,
                                                          jlong maxResourceBytes,
                                                          jlong maxMetaBytes, jintArray status) {
    writeStatus(env, status, pbmobi::kInvalidHandle);
    if (path == nullptr) {
        return 0;
    }
    const jsize pathLength = env->GetArrayLength(path);
    if (pathLength <= 0) {
        return 0;
    }
    std::vector<char> pathBytes(static_cast<size_t>(pathLength) + 1, '\0');
    env->GetByteArrayRegion(path, 0, pathLength, reinterpret_cast<jbyte*>(pathBytes.data()));
    if (env->ExceptionCheck()) {
        return 0;
    }

    pbmobi::Limits limits;
    if (maxTextBytes > 0) {
        limits.maxTextBytes = static_cast<size_t>(maxTextBytes);
    }
    if (maxPartBytes > 0) {
        limits.maxPartBytes = static_cast<size_t>(maxPartBytes);
    }
    if (maxResourceBytes > 0) {
        limits.maxResourceBytes = static_cast<size_t>(maxResourceBytes);
    }
    if (maxMetaBytes > 0) {
        limits.maxMetaBytes = static_cast<size_t>(maxMetaBytes);
    }

    int openStatus = pbmobi::kOk;
    MobiDocument* document = MobiDocument::open(pathBytes.data(), limits, &openStatus);
    writeStatus(env, status, openStatus);
    if (document == nullptr) {
        return 0;
    }
    registerHandle(document);
    return handleOf(document);
}

JNIEXPORT void JNICALL
Java_app_particlebook_android_reader_mobi_MobiNative_close(JNIEnv* /*env*/, jobject /*thiz*/,
                                                           jlong handle) {
    const MobiDocument* document = liveDocument(handle);
    if (document == nullptr || !unregisterHandle(document)) {
        // 重复 close / 陈旧句柄：静默忽略，绝不 delete 一个不认识或已经释放的指针。
        return;
    }
    delete document;
}

JNIEXPORT jint JNICALL
Java_app_particlebook_android_reader_mobi_MobiNative_flavor(JNIEnv* /*env*/, jobject /*thiz*/,
                                                            jlong handle) {
    const MobiDocument* document = liveDocument(handle);
    if (document == nullptr) {
        return -1;
    }
    return static_cast<jint>(document->flavor());
}

JNIEXPORT jbyteArray JNICALL
Java_app_particlebook_android_reader_mobi_MobiNative_title(JNIEnv* env, jobject /*thiz*/,
                                                           jlong handle) {
    const MobiDocument* document = liveDocument(handle);
    if (document == nullptr) {
        return nullptr;
    }
    return toByteArray(env, document->title());
}

JNIEXPORT jbyteArray JNICALL
Java_app_particlebook_android_reader_mobi_MobiNative_author(JNIEnv* env, jobject /*thiz*/,
                                                            jlong handle) {
    const MobiDocument* document = liveDocument(handle);
    if (document == nullptr) {
        return nullptr;
    }
    return toByteArray(env, document->author());
}

JNIEXPORT jint JNICALL
Java_app_particlebook_android_reader_mobi_MobiNative_partCount(JNIEnv* /*env*/, jobject /*thiz*/,
                                                               jlong handle) {
    const MobiDocument* document = liveDocument(handle);
    if (document == nullptr) {
        return 0;
    }
    const size_t count = document->partCount();
    if (count > static_cast<size_t>(0x7fffffff)) {
        return 0;
    }
    return static_cast<jint>(count);
}

JNIEXPORT jbyteArray JNICALL
Java_app_particlebook_android_reader_mobi_MobiNative_partBytes(JNIEnv* env, jobject /*thiz*/,
                                                               jlong handle, jint index) {
    const MobiDocument* document = liveDocument(handle);
    if (document == nullptr || index < 0) {
        return nullptr;
    }
    size_t size = 0;
    const unsigned char* data = document->partData(static_cast<size_t>(index), &size);
    return toByteArray(env, data, size);
}

JNIEXPORT jint JNICALL
Java_app_particlebook_android_reader_mobi_MobiNative_resourceCount(JNIEnv* /*env*/,
                                                                   jobject /*thiz*/,
                                                                   jlong handle) {
    const MobiDocument* document = liveDocument(handle);
    if (document == nullptr) {
        return 0;
    }
    const size_t count = document->resourceCount();
    if (count > static_cast<size_t>(0x7fffffff)) {
        return 0;
    }
    return static_cast<jint>(count);
}

JNIEXPORT jbyteArray JNICALL
Java_app_particlebook_android_reader_mobi_MobiNative_resourceBytes(JNIEnv* env, jobject /*thiz*/,
                                                                   jlong handle, jint uid,
                                                                   jintArray status) {
    writeStatus(env, status, pbmobi::kInvalidHandle);
    const MobiDocument* document = liveDocument(handle);
    if (document == nullptr || uid < 0) {
        return nullptr;
    }
    size_t size = 0;
    int resourceStatus = pbmobi::kOk;
    const unsigned char* data =
            document->resourceData(static_cast<size_t>(uid), &size, &resourceStatus);
    writeStatus(env, status, resourceStatus);
    return toByteArray(env, data, size);
}

}  // extern "C"
