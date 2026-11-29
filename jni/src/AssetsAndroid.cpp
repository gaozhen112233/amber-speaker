#include "AssetsAndroid.hpp"

#include <android/log.h>

#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <dirent.h>

namespace amber {

void AssetPack::Open(JNIEnv* env, jobject manager)
{
    manager_ = AAssetManager_fromJava(env, manager);
}

/**
 * 绝对路径（首字符是 '/'）走文件系统，其余走 APK 内的 assets。
 *
 * <p>为什么要这样：模型的贴图体积大、又是各自作者的版权作品，不能随 APK 分发，
 * 于是有「无模型空壳包」——包只带代码，模型由用户自己放到 /sdcard/amber/model/。
 * 这一条分支就是让同一份加载代码能同时读「包内」和「包外」。
 */
bool AssetPack::Read(const std::string& path, std::vector<char>& out) const
{
    if (!path.empty() && path[0] == '/')
    {
        std::FILE* file = std::fopen(path.c_str(), "rb");
        if (!file) return false;
        std::fseek(file, 0, SEEK_END);
        const long length = std::ftell(file);
        std::rewind(file);
        out.resize(length > 0 ? static_cast<size_t>(length) : 0);
        const size_t read = out.empty() ? 0 : std::fread(out.data(), 1, out.size(), file);
        std::fclose(file);
        return read == out.size();
    }
    if (!manager_) return false;
    AAsset* asset = AAssetManager_open(manager_, path.c_str(), AASSET_MODE_BUFFER);
    if (!asset) return false;
    const off64_t length = AAsset_getLength64(asset);
    out.resize(static_cast<size_t>(length));
    const int read = static_cast<int>(AAsset_read(asset, out.data(), static_cast<size_t>(length)));
    AAsset_close(asset);
    return read == static_cast<int>(length);
}

std::vector<std::string> AssetPack::List(const std::string& directory) const
{
    std::vector<std::string> names;
    if (!directory.empty() && directory[0] == '/')
    {
        DIR* dir = opendir(directory.c_str());
        if (!dir) return names;
        while (struct dirent* entry = readdir(dir))
        {
            std::string one(entry->d_name);
            if (one.empty() || one[0] == '.') continue;
            names.push_back(one);
        }
        closedir(dir);
        std::sort(names.begin(), names.end());
        return names;
    }
    if (!manager_) return names;
    AAssetDir* dir = AAssetManager_openDir(manager_, directory.c_str());
    if (!dir) return names;
    while (const char* name = AAssetDir_getNextFileName(dir))
    {
        std::string one(name);
        if (one.empty() || one[0] == '.') continue;
        names.push_back(one);
    }
    AAssetDir_close(dir);
    std::sort(names.begin(), names.end());
    return names;
}

// ------------------------------------------------------------------ Platform

void LogLine(const char* message)
{
    __android_log_write(ANDROID_LOG_INFO, "AmberGL", message);
}

void* AlignedAlloc(std::size_t size, std::size_t alignment)
{
    void* memory = nullptr;
    // posix_memalign 要求 alignment 是 sizeof(void*) 的幂次倍，对齐小于指针宽度时退化成 malloc。
    if (alignment < sizeof(void*)) return malloc(size);
    return posix_memalign(&memory, alignment, size) == 0 ? memory : nullptr;
}

void AlignedFree(void* memory)
{
    free(memory);
}

}  // namespace amber
