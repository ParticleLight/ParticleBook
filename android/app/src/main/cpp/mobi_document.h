/** @file mobi_document.h
 *
 *  MOBI / AZW / AZW3 的 libmobi 封装：一次打开，暴露「markup 分片 + 图片资源 + 元数据」。
 *
 *  这一层刻意不含 JNI：libmobi 的调用序列（加载 → 拒绝加密 → 解包 rawml → 收集分片）是整块逻辑，
 *  放在纯 C++ 里才能用本机 cmake 构建的 libmobi 直接跑真实样本验证（见 VENDOR.md 的验证命令），
 *  JNI 只负责把结果搬进 Java 世界。分片与资源都只借用 libmobi 的缓冲区，不做拷贝；
 *  句柄一旦关闭，所有指针立即失效。
 *
 *  所有权（libmobi 0.12 的实际约定，升级版本时必须重新核对）：
 *  - rawml->markup 是重建后的独立副本，归 rawml 所有；
 *  - rawml->flow 归 rawml 所有（mobi_free_rawml → mobi_free_part(flow, true)），解析完成后即无用；
 *  - rawml->resources 的 data **指向 PDB 记录**（mobi_free_rawml 明确不释放它），
 *    所以 MOBIData 必须活得比 MOBIRawml 久，析构顺序不能反。
 */
#ifndef PARTICLEBOOK_MOBI_DOCUMENT_H
#define PARTICLEBOOK_MOBI_DOCUMENT_H

#include <cstddef>
#include <string>
#include <unordered_map>
#include <vector>

#include <mobi.h>

namespace pbmobi {

/**
 * 失败码。1..16 是 libmobi 的 MOBI_RET 原值直接透传，>=100 是这一层自己产生的；
 * Kotlin 侧 MobiErrors 有同名常量表，两边的数字必须同步修改。
 */
enum Status : int {
    kOk = 0,
    /** 路径为空 / 句柄为 0 / 句柄已被关闭。 */
    kInvalidHandle = 100,
    /** 文件打不开或不是 MOBI 家族容器（路径为空时也走这里）。 */
    kFileUnreadable = 101,
    /** 解压后正文、单个 markup 分片或单张图片超过上限。 */
    kLimitExceeded = 102,
    /** markup 分片下标或资源 uid 不存在。 */
    kIndexOutOfRange = 103,
    /** uid 存在，但那是一条字体 / 音频 / 样式资源，不是能解码的图片。 */
    kNotAnImage = 104,
};

/**
 * 打开文档时的硬上限。默认值按「50 MB 以上的书不能把进程拖进 OOM」定：
 * libmobi 解包 rawml 时正文会有 text/flow/markup 三份拷贝同时存在，128 MB 正文的峰值约 400 MB，
 * 是 64 位 Android 上还能接受的上限；再大的文件宁可明确报错，也不要在解析中途被系统杀掉。
 */
struct Limits {
    /** 解压后正文上限（字节）。超过直接拒绝，不进入解包。 */
    size_t maxTextBytes = 128u << 20;
    /**
     * 单个 markup 分片上限。
     *
     * 有 skel/frag 索引的 KF8 里分片是一章的量级；没有索引的老式 MOBI6 会退化成
     * 「整本正文一个分片」，所以这里不能按章节大小设，只能贴着正文上限的一半走。
     * 真正的护栏是 maxTextBytes，这条只用来拦「分片比整本书还大」的损坏文件。
     */
    size_t maxPartBytes = 64u << 20;
    /** 单张图片上限，与 Kotlin 侧 TextImage.MAX_BYTES 对齐。 */
    size_t maxResourceBytes = 8u << 20;
    /** 书名 / 作者上限，防止损坏的 EXTH 把超长垃圾读进内存。 */
    size_t maxMetaBytes = 4u << 10;
};

/** 容器类型；与 Kotlin 侧 MobiDocument.flavor 的字符串一一对应，只用于日志与诊断。 */
enum Flavor : int {
    kFlavorMobi6 = 0,
    kFlavorKf8 = 1,
    kFlavorHybrid = 2,
};

class MobiDocument {
public:
    /**
     * 打开并解包一本 MOBI。
     *
     * 失败返回 nullptr 并把原因写进 status（status 不可为 nullptr）；
     * 所有失败路径都在函数内部释放已分配的 libmobi 结构，调用方不需要（也无法）清理。
     */
    static MobiDocument* open(const char* path, const Limits& limits, int* status);

    ~MobiDocument();
    MobiDocument(const MobiDocument&) = delete;
    MobiDocument& operator=(const MobiDocument&) = delete;

    int flavor() const { return flavor_; }
    /** 已 trim 的 UTF-8 书名；没有就是空串。 */
    const std::string& title() const { return title_; }
    /** 已 trim 的 UTF-8 作者；没有就是空串。 */
    const std::string& author() const { return author_; }

    size_t partCount() const { return parts_.size(); }
    size_t resourceCount() const { return resourceCount_; }

    /** 第 index 个 markup 分片的 UTF-8 字节；下标越界返回 nullptr 且 size 置 0。 */
    const unsigned char* partData(size_t index, size_t* size) const;

    /**
     * uid 对应的图片字节。
     *
     * 不存在、不是图片类型或超过 Limits::maxResourceBytes 时返回 nullptr，
     * 并在 status 里给出 kIndexOutOfRange / kNotAnImage / kLimitExceeded。
     */
    const unsigned char* resourceData(size_t uid, size_t* size, int* status) const;

private:
    MobiDocument() = default;

    /** 收集 markup 分片；任一分片超过 maxPartBytes 时把 status 置为 kLimitExceeded。 */
    void collectParts(int* status);
    void collectResources();
    void readMetadata();

    MOBIData* data_ = nullptr;
    MOBIRawml* rawml_ = nullptr;
    std::vector<MOBIPart*> parts_;
    std::unordered_map<size_t, MOBIPart*> resources_;
    size_t resourceCount_ = 0;
    std::string title_;
    std::string author_;
    int flavor_ = kFlavorMobi6;
    Limits limits_;
};

}  // namespace pbmobi

#endif  // PARTICLEBOOK_MOBI_DOCUMENT_H
