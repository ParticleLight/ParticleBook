/** @file mobi_document.cpp
 *
 *  libmobi 0.12 的调用序列封装。这里只做三件事：把文件解包成 rawml、把分片与图片资源
 *  记成下标可寻址的表、把元数据转成 UTF-8。所有返回值都是借用指针，生命周期跟着句柄。
 */
#include "mobi_document.h"

#include <cstdlib>
#include <cstring>
#include <new>

namespace pbmobi {
namespace {

bool isUtf8Continuation(unsigned char byte) { return (byte & 0xC0u) == 0x80u; }

/** 去掉首尾的 ASCII 空白与控制字符；损坏的 EXTH 里常带一堆 \0 与 \n。 */
std::string trimAscii(const char* raw) {
    if (raw == nullptr) {
        return {};
    }
    const size_t length = std::strlen(raw);
    size_t begin = 0;
    size_t end = length;
    while (begin < end && static_cast<unsigned char>(raw[begin]) <= 0x20u) {
        ++begin;
    }
    while (end > begin && static_cast<unsigned char>(raw[end - 1]) <= 0x20u) {
        --end;
    }
    return std::string(raw + begin, end - begin);
}

/**
 * 把元数据截到上限以内，切口落在 UTF-8 字符边界上。
 *
 * 不截在边界上会让 Kotlin 侧的 UTF-8 解码器吐出一个替换字符，书名里出现乱码比截短更糟。
 */
std::string truncateUtf8(const std::string& text, size_t maxBytes) {
    if (text.size() <= maxBytes) {
        return text;
    }
    size_t cut = maxBytes;
    while (cut > 0 && isUtf8Continuation(static_cast<unsigned char>(text[cut]))) {
        --cut;
    }
    return text.substr(0, cut);
}

/**
 * 主动释放 rawml->flow 并把指针置空。
 *
 * 等价于 libmobi 内部的 mobi_free_part(flow, true)（那个符号没有导出），
 * flow 分片是 mobi_reconstruct_flow 里 malloc 出来的独立副本，可以安全 free。
 * 正文已经搬到 markup 里，留着 flow 等于让整本书多常驻一份内存。
 */
void releaseFlow(MOBIRawml* rawml) {
    if (rawml == nullptr || rawml->flow == nullptr) {
        return;
    }
    MOBIPart* current = rawml->flow;
    while (current != nullptr) {
        MOBIPart* next = current->next;
        std::free(current->data);
        std::free(current);
        current = next;
    }
    // 置空后 mobi_free_rawml 里的 mobi_free_part(NULL, true) 是空操作。
    rawml->flow = nullptr;
}

/** libmobi 的 MOBI_RET 与 Status 在 0..16 上数值一致，直接透传；其余失败码在这一层另给。 */
int passThrough(MOBI_RET ret) { return static_cast<int>(ret); }

}  // namespace

MobiDocument* MobiDocument::open(const char* path, const Limits& limits, int* status) {
    if (status == nullptr) {
        return nullptr;
    }
    *status = kOk;
    if (path == nullptr || path[0] == '\0') {
        *status = kFileUnreadable;
        return nullptr;
    }

    MOBIData* data = mobi_init();
    if (data == nullptr) {
        *status = passThrough(MOBI_MALLOC_FAILED);
        return nullptr;
    }

    MOBI_RET ret = mobi_load_filename(data, path);
    if (ret != MOBI_SUCCESS) {
        mobi_free(data);
        *status = ret == MOBI_FILE_NOT_FOUND ? kFileUnreadable : passThrough(ret);
        return nullptr;
    }
    if (mobi_is_encrypted(data)) {
        mobi_free(data);
        *status = passThrough(MOBI_FILE_ENCRYPTED);
        return nullptr;
    }

    // 解包前先按声明的正文规模拦一道：libmobi 解包时 text / flow / markup 三份同时在场，
    // 超限的文件等到 malloc 失败才报错，进程往往已经被系统判成内存大户。
    const size_t textMax = mobi_get_text_maxsize(data);
    if (textMax == MOBI_NOTSET) {
        // 没有正文记录（损坏）或超过 libmobi 的 256MB 内部上限，两种情况都没法读。
        mobi_free(data);
        *status = passThrough(MOBI_FILE_UNSUPPORTED);
        return nullptr;
    }
    if (textMax > limits.maxTextBytes) {
        mobi_free(data);
        *status = kLimitExceeded;
        return nullptr;
    }

    MOBIRawml* rawml = mobi_init_rawml(data);
    if (rawml == nullptr) {
        mobi_free(data);
        *status = passThrough(MOBI_MALLOC_FAILED);
        return nullptr;
    }

    // parse_toc / parse_dict 一律关掉：阅读器只用正文与图片，NCX 与词典索引既占内存又拖慢解包；
    // reconstruct 必须为 true，只有它会把 recindex / kindle:embed 改写成 src="resourceNNNNN.ext"。
    ret = mobi_parse_rawml_opt(rawml, data, /*parse_toc=*/false, /*parse_dict=*/false,
                               /*reconstruct=*/true);
    if (ret != MOBI_SUCCESS) {
        mobi_free_rawml(rawml);
        mobi_free(data);
        *status = passThrough(ret);
        return nullptr;
    }

    MobiDocument* document = new (std::nothrow) MobiDocument();
    if (document == nullptr) {
        mobi_free_rawml(rawml);
        mobi_free(data);
        *status = passThrough(MOBI_MALLOC_FAILED);
        return nullptr;
    }
    document->data_ = data;
    document->rawml_ = rawml;
    document->limits_ = limits;

    // hybrid 必须先判：载入后 m->rh 已经指向 KF8 头，mobi_is_kf8 同样为真，
    // 只有 kf8_boundary_offset 还记得这本书是双格式的。
    if (mobi_is_hybrid(data)) {
        document->flavor_ = kFlavorHybrid;
    } else if (mobi_is_kf8(data)) {
        document->flavor_ = kFlavorKf8;
    } else {
        document->flavor_ = kFlavorMobi6;
    }

    int local = kOk;
    document->collectParts(&local);
    if (local != kOk) {
        // delete 会按正确顺序释放 rawml 与 data，这里不用重复清理。
        delete document;
        *status = local;
        return nullptr;
    }
    document->collectResources();
    document->readMetadata();
    releaseFlow(document->rawml_);

    *status = kOk;
    return document;
}

MobiDocument::~MobiDocument() {
    // 顺序不能反：resources 的 data 别名 PDB 记录，rawml 的节点必须先于 MOBIData 释放。
    if (rawml_ != nullptr) {
        mobi_free_rawml(rawml_);
        rawml_ = nullptr;
    }
    if (data_ != nullptr) {
        mobi_free(data_);
        data_ = nullptr;
    }
    parts_.clear();
    resources_.clear();
}

void MobiDocument::collectParts(int* status) {
    if (rawml_ == nullptr) {
        *status = passThrough(MOBI_DATA_CORRUPT);
        return;
    }
    for (MOBIPart* part = rawml_->markup; part != nullptr; part = part->next) {
        if (part->data == nullptr || part->size == 0) {
            // 空分片对阅读器没有意义，跳过；下标由 parts_ 决定，跳过之后仍然连续。
            continue;
        }
        if (part->size > limits_.maxPartBytes) {
            *status = kLimitExceeded;
            return;
        }
        parts_.push_back(part);
    }
    if (parts_.empty()) {
        *status = passThrough(MOBI_DATA_CORRUPT);
    }
}

void MobiDocument::collectResources() {
    resources_.clear();
    resourceCount_ = 0;
    if (rawml_ == nullptr) {
        return;
    }
    for (MOBIPart* part = rawml_->resources; part != nullptr; part = part->next) {
        // uid 在正常文件里唯一；重复时保留先出现的，后出现的通常是同一张图的不同编码。
        resources_.emplace(part->uid, part);
        ++resourceCount_;
    }
}

void MobiDocument::readMetadata() {
    if (data_ == nullptr) {
        return;
    }
    // 两个函数都返回 malloc 串，调用方负责 free。
    if (char* title = mobi_meta_get_title(data_)) {
        title_ = truncateUtf8(trimAscii(title), limits_.maxMetaBytes);
        std::free(title);
    }
    if (char* author = mobi_meta_get_author(data_)) {
        author_ = truncateUtf8(trimAscii(author), limits_.maxMetaBytes);
        std::free(author);
    }
}

const unsigned char* MobiDocument::partData(size_t index, size_t* size) const {
    if (size != nullptr) {
        *size = 0;
    }
    if (index >= parts_.size()) {
        return nullptr;
    }
    const MOBIPart* part = parts_[index];
    if (part == nullptr || part->data == nullptr) {
        return nullptr;
    }
    if (size != nullptr) {
        *size = part->size;
    }
    return part->data;
}

const unsigned char* MobiDocument::resourceData(size_t uid, size_t* size, int* status) const {
    if (size != nullptr) {
        *size = 0;
    }
    if (status != nullptr) {
        *status = kOk;
    }
    auto found = resources_.find(uid);
    if (found == resources_.end()) {
        if (status != nullptr) {
            *status = kIndexOutOfRange;
        }
        return nullptr;
    }
    const MOBIPart* part = found->second;
    if (part == nullptr || part->data == nullptr || part->size == 0) {
        if (status != nullptr) {
            *status = kNotAnImage;
        }
        return nullptr;
    }
    switch (part->type) {
        case T_JPG:
        case T_GIF:
        case T_PNG:
        case T_BMP:
            break;
        default:
            // 字体 / 音频 / 样式资源也在 resources 里，它们不是能交给图片解码器的字节流。
            if (status != nullptr) {
                *status = kNotAnImage;
            }
            return nullptr;
    }
    if (part->size > limits_.maxResourceBytes) {
        if (status != nullptr) {
            *status = kLimitExceeded;
        }
        return nullptr;
    }
    if (size != nullptr) {
        *size = part->size;
    }
    return part->data;
}

}  // namespace pbmobi
