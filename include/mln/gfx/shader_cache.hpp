#pragma once

#include <cstdint>
#include <initializer_list>
#include <optional>
#include <string>
#include <string_view>

namespace mln {
namespace gfx {

/// Compiled GPU programs kept on disk from one launch to the next: SPIR-V and the pipeline cache for Vulkan,
/// program binaries for OpenGL. Without it, every launch compiles all the shaders again (glslang on the render
/// thread, then the GPU driver), which is most of the first frame on a phone.
///
/// Disabled until a directory is set (the platform picks one in its cache directory). Every entry is a file named
/// after a key that covers everything the compiled result depends on, the library revision included, so a stale
/// or foreign entry is never used: it is simply not found. A corrupt entry is rejected by its reader and rewritten.
class ShaderCache {
public:
    /// The directory to keep the programs in, created if needed; empty disables the cache. Thread-safe.
    static void setDirectory(std::string path);
    static std::string getDirectory();
    static bool isEnabled();

    /// A file name for an entry: `prefix-` followed by a 64-bit FNV-1a hash of the parts and of the library
    /// revision, in hexadecimal.
    static std::string key(std::string_view prefix, std::initializer_list<std::string_view> parts);

    /// The entry's content, or nothing when the cache is disabled or the entry is missing.
    static std::optional<std::string> load(const std::string& name);

    /// Writes the entry atomically (temporary file, then rename). Returns false on failure; never throws.
    static bool store(const std::string& name, const std::string& data);

    /// `store` on a background thread, for callers on the render thread.
    static void storeAsync(std::string name, std::string data);

    /// Removes the entry, if any (when its reader found it unusable).
    static void remove(const std::string& name);

    /// The cache is wiped when it grows past this size, in bytes (entries only change with the library or the
    /// driver, so this only happens after many updates).
    static constexpr std::uint64_t maximumSize = 64 * 1024 * 1024;
};

} // namespace gfx
} // namespace mln
