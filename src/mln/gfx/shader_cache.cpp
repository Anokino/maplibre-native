#include <mln/gfx/shader_cache.hpp>

#include <mln/actor/scheduler.hpp>
#include <mln/util/filesystem.hpp>
#include <mln/util/logging.hpp>
#include <mln/util/version.hpp>

#include <atomic>
#include <cstdio>
#include <filesystem>
#include <fstream>
#include <iterator>
#include <memory>
#include <mutex>
#include <sstream>
#include <system_error>

namespace mln {
namespace gfx {

namespace {

std::mutex& directoryMutex() {
    static std::mutex mutex;
    return mutex;
}

std::string& directory() {
    static std::string path;
    return path;
}

// The background scheduler, held while the cache is enabled: Scheduler::GetBackground only keeps a weak reference,
// and a thread pool that goes away drops the writes still queued. Leaked on purpose: never destroyed at exit.
std::shared_ptr<Scheduler>& writer() {
    static auto* scheduler = new std::shared_ptr<Scheduler>();
    return *scheduler;
}

std::atomic<bool>& enabled() {
    static std::atomic<bool> value{false};
    return value;
}

std::filesystem::path entryPath(const std::string& dir, const std::string& name) {
    return std::filesystem::path(util::pathFromUTF8(dir)) / name;
}

// Wipes the cache when it has grown past its limit. Entries are only replaced when the library or the driver
// changes, so this is rare and a full wipe is simpler than an LRU.
void trim(const std::string& dir) {
    std::error_code ec;
    std::uint64_t total = 0;
    for (const auto& entry : std::filesystem::directory_iterator(util::pathFromUTF8(dir), ec)) {
        std::error_code sizeError;
        if (entry.is_regular_file(sizeError)) {
            total += entry.file_size(sizeError);
        }
    }
    if (ec || total <= ShaderCache::maximumSize) {
        return;
    }
    Log::Info(Event::Shader, "Shader cache over its limit, cleared");
    for (const auto& entry : std::filesystem::directory_iterator(util::pathFromUTF8(dir), ec)) {
        std::error_code removeError;
        std::filesystem::remove(entry.path(), removeError);
    }
}

} // namespace

void ShaderCache::setDirectory(std::string path) {
    if (!path.empty()) {
        std::error_code ec;
        std::filesystem::create_directories(util::pathFromUTF8(path), ec);
        if (ec) {
            Log::Warning(Event::Shader, "Shader cache disabled, can't create " + path + ": " + ec.message());
            path.clear();
        } else {
            trim(path);
        }
    }
    std::shared_ptr<Scheduler> previousWriter;
    {
        std::scoped_lock lock(directoryMutex());
        enabled() = !path.empty();
        if (path.empty()) {
            previousWriter = std::move(writer());
            writer().reset();
        } else if (!writer()) {
            writer() = Scheduler::GetBackground();
        }
        directory() = std::move(path);
    }
    if (previousWriter) {
        // Writes queued for the directory just left finish (they are dropped by `store` now that it is disabled).
        previousWriter->waitForEmpty();
    }
}

std::string ShaderCache::getDirectory() {
    std::scoped_lock lock(directoryMutex());
    return directory();
}

bool ShaderCache::isEnabled() {
    return enabled();
}

std::string ShaderCache::key(std::string_view prefix, std::initializer_list<std::string_view> parts) {
    // FNV-1a, 64 bits: stable across runs and builds, unlike std::hash.
    std::uint64_t hash = 14695981039346656037ull;
    const auto add = [&hash](std::string_view bytes) {
        for (const char c : bytes) {
            hash ^= static_cast<unsigned char>(c);
            hash *= 1099511628211ull;
        }
        // A separator, so that ("ab", "c") and ("a", "bc") differ.
        hash ^= 0xffu;
        hash *= 1099511628211ull;
    };
    add(version::revision);
    for (const auto part : parts) {
        add(part);
    }
    char hex[17];
    std::snprintf(hex, sizeof(hex), "%016llx", static_cast<unsigned long long>(hash));
    return std::string(prefix) + "-" + hex;
}

std::optional<std::string> ShaderCache::load(const std::string& name) {
    if (!isEnabled()) {
        return std::nullopt;
    }
    const auto dir = getDirectory();
    if (dir.empty()) {
        return std::nullopt;
    }
    std::ifstream file(entryPath(dir, name), std::ios::binary);
    if (!file.is_open()) {
        return std::nullopt;
    }
    std::string data((std::istreambuf_iterator<char>(file)), std::istreambuf_iterator<char>());
    if (file.bad() || data.empty()) {
        return std::nullopt;
    }
    return data;
}

bool ShaderCache::store(const std::string& name, const std::string& data) {
    if (!isEnabled() || data.empty()) {
        return false;
    }
    const auto dir = getDirectory();
    if (dir.empty()) {
        return false;
    }
    try {
        // A temporary name per writer: two processes or threads writing the same entry must not mix their bytes.
        static std::atomic<unsigned> counter{0};
        std::ostringstream tmpName;
        tmpName << name << ".tmp-" << std::hex << reinterpret_cast<std::uintptr_t>(&counter) << "-" << counter++;
        const auto tmp = entryPath(dir, tmpName.str());
        {
            std::ofstream file(tmp, std::ios::binary | std::ios::trunc);
            if (!file.is_open()) {
                return false;
            }
            file.write(data.data(), static_cast<std::streamsize>(data.size()));
            if (!file) {
                file.close();
                std::error_code ec;
                std::filesystem::remove(tmp, ec);
                return false;
            }
        }
        std::error_code ec;
        std::filesystem::rename(tmp, entryPath(dir, name), ec);
        if (ec) {
            std::filesystem::remove(tmp, ec);
            return false;
        }
        return true;
    } catch (const std::exception& e) {
        Log::Warning(Event::Shader, std::string("Can't write to the shader cache: ") + e.what());
        return false;
    }
}

void ShaderCache::storeAsync(std::string name, std::string data) {
    if (!isEnabled() || data.empty()) {
        return;
    }
    std::shared_ptr<Scheduler> scheduler;
    {
        std::scoped_lock lock(directoryMutex());
        scheduler = writer();
    }
    if (!scheduler) {
        return;
    }
    scheduler->schedule([name = std::move(name), data = std::move(data)]() { ShaderCache::store(name, data); });
}

void ShaderCache::remove(const std::string& name) {
    const auto dir = getDirectory();
    if (dir.empty()) {
        return;
    }
    std::error_code ec;
    std::filesystem::remove(entryPath(dir, name), ec);
}

} // namespace gfx
} // namespace mln
