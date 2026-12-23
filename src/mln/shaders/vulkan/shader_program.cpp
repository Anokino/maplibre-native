#include <mln/shaders/vulkan/shader_program.hpp>

#include <mln/gfx/render_pass.hpp>
#include <mln/gfx/shader_cache.hpp>
#include <mln/vulkan/context.hpp>
#include <mln/vulkan/renderer_backend.hpp>
#include <mln/vulkan/renderable_resource.hpp>
#include <mln/vulkan/uniform_buffer.hpp>
#include <mln/vulkan/vertex_attribute.hpp>
#include <mln/shaders/program_parameters.hpp>
#include <mln/shaders/shader_manifest.hpp>
#include <mln/shaders/vulkan/common.hpp>
#include <mln/util/logging.hpp>

#include <cstring>
#include <string_view>
#include <utility>
#include <algorithm>

#include <glslang/Public/ShaderLang.h>
#include <glslang/Public/ResourceLimits.h>
#include <SPIRV/GlslangToSpv.h>

using namespace std::string_literals;

namespace mln {

namespace vulkan {

namespace {

// Everything besides the sources that the SPIR-V depends on: part of its cache key.
#ifndef NDEBUG
constexpr std::string_view spirvCompilerOptions = "glslang vk1.0 spv1.0 glsl450 optimize-size debug-info validate";
#else
constexpr std::string_view spirvCompilerOptions = "glslang vk1.0 spv1.0 glsl450 optimize-size strip-debug-info";
#endif

constexpr uint32_t spirvMagic = 0x07230203;

// A cache entry: the vertex module's length in words, then both modules.
std::string packSpirv(const std::vector<uint32_t>& vertex, const std::vector<uint32_t>& fragment) {
    const auto vertexWords = static_cast<uint32_t>(vertex.size());
    std::string data(sizeof(uint32_t) * (1 + vertex.size() + fragment.size()), '\0');
    std::memcpy(data.data(), &vertexWords, sizeof(uint32_t));
    std::memcpy(data.data() + sizeof(uint32_t), vertex.data(), vertex.size() * sizeof(uint32_t));
    std::memcpy(
        data.data() + sizeof(uint32_t) * (1 + vertex.size()), fragment.data(), fragment.size() * sizeof(uint32_t));
    return data;
}

bool unpackSpirv(const std::string& data, std::vector<uint32_t>& vertex, std::vector<uint32_t>& fragment) {
    if (data.size() % sizeof(uint32_t) != 0 || data.size() < 3 * sizeof(uint32_t)) return false;
    const std::size_t totalWords = data.size() / sizeof(uint32_t) - 1;
    uint32_t vertexWords = 0;
    std::memcpy(&vertexWords, data.data(), sizeof(uint32_t));
    // Each module holds at least its five-word header.
    if (vertexWords < 5 || vertexWords + 5 > totalWords) return false;
    vertex.resize(vertexWords);
    fragment.resize(totalWords - vertexWords);
    std::memcpy(vertex.data(), data.data() + sizeof(uint32_t), vertex.size() * sizeof(uint32_t));
    std::memcpy(
        fragment.data(), data.data() + sizeof(uint32_t) * (1 + vertex.size()), fragment.size() * sizeof(uint32_t));
    return vertex.front() == spirvMagic && fragment.front() == spirvMagic;
}

} // namespace

ShaderProgram::ShaderProgram(shaders::BuiltIn shaderID,
                             const std::string& name,
                             const std::string_view& vertex,
                             const std::string_view& fragment,
                             const ProgramParameters& programParameters,
                             const mln::unordered_map<std::string, std::string>& additionalDefines,
                             RendererBackend& backend_,
                             gfx::ContextObserver& observer)
    : ShaderProgramBase(),
      shaderName(name),
      backend(backend_),
      context(static_cast<Context&>(backend.getContext())) {
    pipelines = std::make_shared<std::unordered_map<std::size_t, vk::UniquePipeline>>();

    std::string defineStr = programParameters.getDefinesString() + "\n\n";
    for (const auto& define : additionalDefines) {
        defineStr += "#define " + define.first + " " + define.second + "\n";
    }

    const auto& renderableResource = backend.getDefaultRenderable().getResource<SurfaceRenderableResource>();
    if (renderableResource.hasSurfaceTransformSupport()) {
        defineStr += "#define USE_SURFACE_TRANSFORM";
    }

    observer.onPreCompileShader(shaderID, gfx::Backend::Type::Vulkan, defineStr);

    constexpr auto targetClientVersion = glslang::EShTargetVulkan_1_0;
    constexpr auto targetLanguageVersion = glslang::EShTargetSpv_1_0;
    constexpr auto defaultVersion = 450;
    constexpr auto messages = EShMsgSpvRules | EShMsgVulkanRules;
    const auto defaultResources = GetDefaultResources();

    const auto compileGlsl = [&](const EShLanguage& language, const std::string_view& data, const char* prelude) {
        glslang::TShader glslShader(language);

        const auto preamble = defineStr + "\n" + prelude;
        const std::string shaderStr = std::string("#version ") + std::to_string(defaultVersion) + "\n" + data.data();
        const char* shaderData = shaderStr.data();
        const int shaderDataSize = static_cast<int>(shaderStr.size());

        glslShader.setPreamble(preamble.c_str());
        glslShader.setStringsWithLengths(&shaderData, &shaderDataSize, 1);
        glslShader.setEnvClient(glslang::EShClientVulkan, targetClientVersion);
        glslShader.setEnvTarget(glslang::EShTargetSpv, targetLanguageVersion);
        glslShader.setEntryPoint("main");

        if (!glslShader.parse(defaultResources, defaultVersion, ENoProfile, false, true, messages)) {
            mln::Log::Error(mln::Event::Shader, shaderName + " - " + glslShader.getInfoLog());
            observer.onShaderCompileFailed(shaderID, gfx::Backend::Type::Vulkan, defineStr);
            return std::vector<uint32_t>();
        }

        glslang::TProgram glslProgram;
        glslProgram.addShader(&glslShader);

        if (!glslProgram.link(messages)) {
            mln::Log::Error(mln::Event::Shader, shaderName + " - " + glslProgram.getInfoLog());
            observer.onShaderCompileFailed(shaderID, gfx::Backend::Type::Vulkan, defineStr);
            return std::vector<uint32_t>();
        }

        const auto intermediate = glslProgram.getIntermediate(language);

        glslang::SpvOptions options;

        options.disableOptimizer = false;
        options.optimizeSize = true;

#ifndef NDEBUG
        options.generateDebugInfo = true;
        options.validate = true;
#else
        options.stripDebugInfo = true;
#endif

        std::vector<uint32_t> spirv;
        glslang::GlslangToSpv(*intermediate, spirv, &options);

        return spirv;
    };

    const char* vertexPrelude = shaders::ShaderSource<shaders::BuiltIn::Prelude, gfx::Backend::Type::Vulkan>::vertex;
    const char* fragmentPrelude =
        shaders::ShaderSource<shaders::BuiltIn::Prelude, gfx::Backend::Type::Vulkan>::fragment;

    // SPIR-V compiled at a previous launch: glslang takes most of the time it takes to create a program.
    const std::string spirvCacheName =
        gfx::ShaderCache::isEnabled()
            ? gfx::ShaderCache::key(
                  "spirv",
                  {spirvCompilerOptions, shaderName, defineStr, vertexPrelude, vertex, fragmentPrelude, fragment})
            : std::string();
    std::vector<uint32_t> vertexSpirv;
    std::vector<uint32_t> fragmentSpirv;
    if (!spirvCacheName.empty()) {
        if (const auto cached = gfx::ShaderCache::load(spirvCacheName)) {
            if (!unpackSpirv(*cached, vertexSpirv, fragmentSpirv)) {
                gfx::ShaderCache::remove(spirvCacheName);
                vertexSpirv.clear();
                fragmentSpirv.clear();
            }
        }
    }

    if (vertexSpirv.empty() || fragmentSpirv.empty()) {
        vertexSpirv = compileGlsl(EShLanguage::EShLangVertex, vertex, vertexPrelude);
        fragmentSpirv = compileGlsl(EShLanguage::EShLangFragment, fragment, fragmentPrelude);

        if (vertexSpirv.empty() || fragmentSpirv.empty()) return;

        if (!spirvCacheName.empty()) {
            gfx::ShaderCache::storeAsync(spirvCacheName, packSpirv(vertexSpirv, fragmentSpirv));
        }
    }

    const auto& device = backend.getDevice();
    const auto& dispatcher = backend.getDispatcher();

    vertexShader = device->createShaderModuleUnique(
        vk::ShaderModuleCreateInfo(vk::ShaderModuleCreateFlags(), vertexSpirv), nullptr, dispatcher);
    fragmentShader = device->createShaderModuleUnique(
        vk::ShaderModuleCreateInfo(vk::ShaderModuleCreateFlags(), fragmentSpirv), nullptr, dispatcher);

    backend.setDebugName(vertexShader.get(), shaderName + ".vert");
    backend.setDebugName(fragmentShader.get(), shaderName + ".frag");

    observer.onPostCompileShader(shaderID, gfx::Backend::Type::Vulkan, defineStr);
}

ShaderProgram::~ShaderProgram() noexcept {
    if (pipelines->empty()) {
        return;
    }

    context.enqueueDeletion([ptr = std::move(pipelines)](auto&) mutable { ptr.reset(); });
}

const vk::UniquePipeline& ShaderProgram::getPipeline(const PipelineInfo& pipelineInfo) {
    auto& pipeline = pipelines->operator[](pipelineInfo.hash());
    if (pipeline) return pipeline;

    const auto vertexInputState = vk::PipelineVertexInputStateCreateInfo()
                                      .setVertexBindingDescriptions(pipelineInfo.inputBindings)
                                      .setVertexAttributeDescriptions(pipelineInfo.inputAttributes);

    const auto inputAssemblyState = vk::PipelineInputAssemblyStateCreateInfo().setTopology(pipelineInfo.topology);

    const auto renderableExtent = pipelineInfo.viewExtent;

    const vk::Viewport viewportExtent(0.0f, 0.0f, renderableExtent.width, renderableExtent.height, 0.0f, 1.0f);
    const vk::Rect2D scissorRect({}, {renderableExtent.width, renderableExtent.height});

    const auto viewportState = vk::PipelineViewportStateCreateInfo()
                                   .setViewportCount(1)
                                   .setPViewports(&viewportExtent)
                                   .setScissorCount(1)
                                   .setPScissors(&scissorRect);

    const auto rasterState = vk::PipelineRasterizationStateCreateInfo()
                                 .setCullMode(pipelineInfo.cullMode)
                                 .setFrontFace(pipelineInfo.frontFace)
                                 .setPolygonMode(pipelineInfo.polygonMode)
                                 .setLineWidth(1.0f);

    const auto multisampleState = vk::PipelineMultisampleStateCreateInfo().setRasterizationSamples(
        vk::SampleCountFlagBits::e1);

    const auto stencilState = vk::StencilOpState()
                                  .setCompareOp(pipelineInfo.stencilFunction)
                                  .setPassOp(pipelineInfo.stencilPass)
                                  .setFailOp(pipelineInfo.stencilFail)
                                  .setDepthFailOp(pipelineInfo.stencilDepthFail);

    const auto depthStencilState = vk::PipelineDepthStencilStateCreateInfo()
                                       .setDepthTestEnable(pipelineInfo.depthTest)
                                       .setDepthWriteEnable(pipelineInfo.depthWrite)
                                       .setDepthBoundsTestEnable(false)
                                       .setMinDepthBounds(0.0f)
                                       .setMaxDepthBounds(1.0f)
                                       .setDepthCompareOp(pipelineInfo.depthFunction)
                                       .setStencilTestEnable(pipelineInfo.stencilTest)
                                       .setFront(stencilState)
                                       .setBack(stencilState);

    const auto colorBlendAttachments = vk::PipelineColorBlendAttachmentState()
                                           .setBlendEnable(pipelineInfo.colorBlend)
                                           .setColorBlendOp(pipelineInfo.colorBlendFunction)
                                           .setSrcColorBlendFactor(pipelineInfo.srcBlendFactor)
                                           .setDstColorBlendFactor(pipelineInfo.dstBlendFactor)
                                           .setAlphaBlendOp(pipelineInfo.colorBlendFunction)
                                           .setSrcAlphaBlendFactor(pipelineInfo.srcBlendFactor)
                                           .setDstAlphaBlendFactor(pipelineInfo.dstBlendFactor)
                                           .setColorWriteMask(pipelineInfo.colorMask);

    const auto colorBlendState = vk::PipelineColorBlendStateCreateInfo()
                                     .setAttachmentCount(1)
                                     .setPAttachments(&colorBlendAttachments)
                                     .setLogicOpEnable(VK_FALSE)
                                     .setLogicOp(vk::LogicOp::eCopy);

    // values available for core 1.0
    // vk::DynamicState::eViewport,
    // vk::DynamicState::eScissor,
    // vk::DynamicState::eLineWidth,
    // vk::DynamicState::eStencilCompareMask,
    // vk::DynamicState::eStencilWriteMask,
    // vk::DynamicState::eStencilReference,
    // vk::DynamicState::eBlendConstants,
    // vk::DynamicState::eDepthBias,
    // vk::DynamicState::eDepthBounds,

    const auto& dynamicValues = pipelineInfo.getDynamicStates(backend);
    const vk::PipelineDynamicStateCreateInfo dynamicState({}, dynamicValues);

    const auto& device = backend.getDevice();
    const auto& dispatcher = backend.getDispatcher();
    const auto& pipelineLayout = pipelineInfo.usePushConstants ? context.getPushConstantPipelineLayout()
                                                               : context.getGeneralPipelineLayout();

    const std::array<vk::PipelineShaderStageCreateInfo, 2> shaderStages = {
        vk::PipelineShaderStageCreateInfo()
            .setStage(vk::ShaderStageFlagBits::eVertex)
            .setModule(vertexShader.get())
            .setPName("main"),

        vk::PipelineShaderStageCreateInfo()
            .setStage(vk::ShaderStageFlagBits::eFragment)
            .setModule(fragmentShader.get())
            .setPName("main")};

    const auto pipelineCreateInfo = vk::GraphicsPipelineCreateInfo()
                                        .setStages(shaderStages)
                                        .setPVertexInputState(&vertexInputState)
                                        .setPInputAssemblyState(&inputAssemblyState)
                                        .setPViewportState(&viewportState)
                                        .setPRasterizationState(&rasterState)
                                        .setPMultisampleState(&multisampleState)
                                        .setPDepthStencilState(&depthStencilState)
                                        .setPColorBlendState(&colorBlendState)
                                        .setPDynamicState(&dynamicState)
                                        .setLayout(pipelineLayout.get())
                                        .setRenderPass(pipelineInfo.renderPass);

    pipeline = std::move(
        device->createGraphicsPipelineUnique(context.getPipelineCache(), pipelineCreateInfo, nullptr, dispatcher)
            .value);
    context.onPipelineCreated();
    backend.setDebugName(pipeline.get(), shaderName + "_pipeline");

    return pipeline;
}

bool ShaderProgram::hasTextures() const {
    return std::any_of(
        textureBindings.begin(), textureBindings.end(), [](const auto& texture) { return texture.has_value(); });
}

void ShaderProgram::initVertexAttribute(const shaders::AttributeInfo& info) {
    const auto index = static_cast<int>(info.index);
#if !defined(NDEBUG)
    // Indexes must be unique, if there's a conflict check the `attributes` array in the shader
    vertexAttributes.visitAttributes([&](const gfx::VertexAttribute& attrib) { assert(attrib.getIndex() != index); });
#endif
    vertexAttributes.set(info.id, index, info.dataType, 1);

    if (info.ubo != -1) {
        auto& attrib = static_cast<VertexAttribute&>(*vertexAttributes.get(info.id));
        attrib.setUBO(info.ubo);
    }
}

void ShaderProgram::initInstanceAttribute(const shaders::AttributeInfo& info) {
    // Index is the block index of the instance attribute
    const auto index = static_cast<int>(info.index);
#if !defined(NDEBUG)
    // Indexes must not be reused by regular attributes or uniform blocks
    // More than one instance attribute can have the same index, if they share the block
    instanceAttributes.visitAttributes([&](const gfx::VertexAttribute& attrib) { assert(attrib.getIndex() != index); });
#endif
    instanceAttributes.set(info.id, index, info.dataType, 1);

    if (info.ubo != -1) {
        auto& attrib = static_cast<VertexAttribute&>(*instanceAttributes.get(info.id));
        attrib.setUBO(info.ubo);
    }
}

void ShaderProgram::initTexture(const shaders::TextureInfo& info) {
    assert(info.id < textureBindings.size());
    if (info.id >= textureBindings.size()) {
        return;
    }
    textureBindings[info.id] = info.index;
}

} // namespace vulkan
} // namespace mln
