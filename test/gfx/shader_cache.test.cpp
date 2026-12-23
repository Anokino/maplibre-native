#include <mln/gfx/shader_cache.hpp>
#include <mln/test/util.hpp>

#include <chrono>
#include <filesystem>
#include <fstream>
#include <thread>

using namespace mln;
using gfx::ShaderCache;

namespace {

// Each test works in its own directory and leaves the cache disabled.
class ShaderCacheDirectory {
public:
    explicit ShaderCacheDirectory(const std::string& name)
        : path((std::filesystem::temp_directory_path() / ("mbgl-shader-cache-" + name)).string()) {
        std::filesystem::remove_all(path);
        ShaderCache::setDirectory(path);
    }
    ~ShaderCacheDirectory() {
        ShaderCache::setDirectory({});
        std::error_code ec;
        std::filesystem::remove_all(path, ec);
    }
    const std::string path;
};

} // namespace

TEST(ShaderCache, DisabledByDefault) {
    ShaderCache::setDirectory({});
    EXPECT_FALSE(ShaderCache::isEnabled());
    EXPECT_FALSE(ShaderCache::store("entry", "data"));
    EXPECT_FALSE(ShaderCache::load("entry"));
}

TEST(ShaderCache, KeyCoversEveryPart) {
    const auto key = ShaderCache::key("spirv", {"symbol", "#define A\n", "void main() {}"});
    EXPECT_EQ(key, ShaderCache::key("spirv", {"symbol", "#define A\n", "void main() {}"}));
    EXPECT_EQ(0u, key.rfind("spirv-", 0));
    EXPECT_EQ(std::string("spirv-").size() + 16, key.size());
    EXPECT_NE(key, ShaderCache::key("spirv", {"symbol", "#define B\n", "void main() {}"}));
    EXPECT_NE(key, ShaderCache::key("spirv", {"symbol#define A\n", "void main() {}"}));
}

TEST(ShaderCache, StoresAndLoads) {
    ShaderCacheDirectory dir("stores");
    ASSERT_TRUE(ShaderCache::isEnabled());
    EXPECT_FALSE(ShaderCache::load("missing"));

    std::string binary("\0\1\2binary\xff", 10);
    EXPECT_TRUE(ShaderCache::store("entry", binary));
    auto loaded = ShaderCache::load("entry");
    ASSERT_TRUE(loaded);
    EXPECT_EQ(binary, *loaded);

    // Replaced as a whole.
    EXPECT_TRUE(ShaderCache::store("entry", "second"));
    EXPECT_EQ("second", ShaderCache::load("entry").value_or(""));

    // No temporary file left behind.
    std::size_t files = 0;
    for (const auto& entry : std::filesystem::directory_iterator(dir.path)) {
        EXPECT_EQ("entry", entry.path().filename().string());
        ++files;
    }
    EXPECT_EQ(1u, files);

    ShaderCache::remove("entry");
    EXPECT_FALSE(ShaderCache::load("entry"));
}

TEST(ShaderCache, StoresInTheBackground) {
    ShaderCacheDirectory dir("async");
    ShaderCache::storeAsync("entry", "data");
    std::optional<std::string> loaded;
    for (int i = 0; i < 200 && !loaded; ++i) {
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
        loaded = ShaderCache::load("entry");
    }
    EXPECT_EQ("data", loaded.value_or(""));
}

TEST(ShaderCache, ClearedPastItsLimit) {
    const std::string path = (std::filesystem::temp_directory_path() / "mbgl-shader-cache-limit").string();
    std::filesystem::remove_all(path);
    std::filesystem::create_directories(path);
    {
        std::ofstream big(std::filesystem::path(path) / "big", std::ios::binary);
        const std::string chunk(1024 * 1024, 'x');
        for (std::uint64_t i = 0; i <= ShaderCache::maximumSize / chunk.size(); ++i) {
            big.write(chunk.data(), static_cast<std::streamsize>(chunk.size()));
        }
    }
    ShaderCache::setDirectory(path);
    EXPECT_FALSE(std::filesystem::exists(std::filesystem::path(path) / "big"));
    EXPECT_TRUE(ShaderCache::isEnabled());
    ShaderCache::setDirectory({});
    std::filesystem::remove_all(path);
}
