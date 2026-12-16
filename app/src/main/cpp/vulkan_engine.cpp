#include "vulkan_engine.h"

#include <android/log.h>
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <dlfcn.h>
#include <vector>

#include "fft_radix2_spv.h"
#include "halation_psf_mul_fp16_spv.h"
#include "halation_psf_mul_fp32_spv.h"
#include "ultra_emulsion_fp16_spv.h"
#include "ultra_emulsion_fp32_spv.h"
#include "ultra_grain_dir_fp16_spv.h"
#include "ultra_grain_dir_fp32_spv.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "SilverLabVK", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "SilverLabVK", __VA_ARGS__)

namespace silverlab {

namespace {
struct FftPushConst {
    int32_t axis;
    float dir;
    float invScale;
    int32_t pad;
};

struct PsfPushConst {
    float halationRadius;
    float turbidityRadius;
    float redWeight;
    float greenWeight;
    float blueWeight;
    float aspect;
};
} // namespace

VulkanEngine& VulkanEngine::instance() {
    static VulkanEngine eng;
    return eng;
}

VulkanEngine::~VulkanEngine() {
    shutdown();
}

VulkanCaps VulkanEngine::probe() {
    std::lock_guard<std::mutex> lock(mu_);
    if (!probed_) {
        probed_ = true;
        if (!initLocked()) {
            caps_.available = false;
            if (caps_.summary.empty()) {
                caps_.summary = "Unavailable (GLES 3.0 fallback)";
            }
        }
    }
    return caps_;
}

bool VulkanEngine::initLocked() {
    libHandle_ = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (!libHandle_) {
        caps_.summary = "No libvulkan.so (GLES 3.0 fallback)";
        return false;
    }

    vkGetInstanceProcAddr_ = reinterpret_cast<PFN_vkGetInstanceProcAddr>(
        dlsym(libHandle_, "vkGetInstanceProcAddr"));
    if (!vkGetInstanceProcAddr_) {
        caps_.summary = "Missing vkGetInstanceProcAddr";
        return false;
    }

    vkCreateInstance_ = reinterpret_cast<PFN_vkCreateInstance>(
        vkGetInstanceProcAddr_(VK_NULL_HANDLE, "vkCreateInstance"));
    if (!vkCreateInstance_) {
        caps_.summary = "Missing vkCreateInstance";
        return false;
    }

    VkApplicationInfo appInfo{};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "SilverLab";
    appInfo.applicationVersion = VK_MAKE_VERSION(0, 38, 0);
    appInfo.pEngineName = "SilverLabUltraCompute";
    appInfo.engineVersion = VK_MAKE_VERSION(1, 0, 0);
    appInfo.apiVersion = VK_API_VERSION_1_1;

    VkInstanceCreateInfo instInfo{};
    instInfo.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    instInfo.pApplicationInfo = &appInfo;

    if (vkCreateInstance_(&instInfo, nullptr, &vkInstance_) != VK_SUCCESS) {
        caps_.summary = "vkCreateInstance failed";
        return false;
    }

#define LOAD_INST(fn)                                                                \
    fn##_ = reinterpret_cast<PFN_##fn>(vkGetInstanceProcAddr_(vkInstance_, #fn));    \
    if (!fn##_) {                                                                    \
        caps_.summary = "Missing " #fn;                                              \
        return false;                                                                \
    }

    LOAD_INST(vkDestroyInstance);
    LOAD_INST(vkEnumeratePhysicalDevices);
    LOAD_INST(vkGetPhysicalDeviceProperties);
    LOAD_INST(vkGetPhysicalDeviceFeatures2);
    LOAD_INST(vkGetPhysicalDeviceMemoryProperties);
    LOAD_INST(vkGetPhysicalDeviceQueueFamilyProperties);
    LOAD_INST(vkEnumerateDeviceExtensionProperties);
    LOAD_INST(vkCreateDevice);
    LOAD_INST(vkGetDeviceProcAddr);
#undef LOAD_INST

    uint32_t gpuCount = 0;
    vkEnumeratePhysicalDevices_(vkInstance_, &gpuCount, nullptr);
    if (gpuCount == 0) {
        caps_.summary = "No Vulkan GPU found";
        return false;
    }
    std::vector<VkPhysicalDevice> gpus(gpuCount);
    vkEnumeratePhysicalDevices_(vkInstance_, &gpuCount, gpus.data());

    // Pick first physical device with a compute queue and >= 16 KB shared memory
    bool found = false;
    for (VkPhysicalDevice pd : gpus) {
        VkPhysicalDeviceProperties props{};
        vkGetPhysicalDeviceProperties_(pd, &props);
        if (props.apiVersion < VK_API_VERSION_1_1) continue;
        if (props.limits.maxComputeSharedMemorySize < 16384) continue;

        uint32_t qCount = 0;
        vkGetPhysicalDeviceQueueFamilyProperties_(pd, &qCount, nullptr);
        std::vector<VkQueueFamilyProperties> qProps(qCount);
        vkGetPhysicalDeviceQueueFamilyProperties_(pd, &qCount, qProps.data());
        for (uint32_t i = 0; i < qCount; ++i) {
            if (qProps[i].queueFlags & VK_QUEUE_COMPUTE_BIT) {
                physDevice_ = pd;
                computeQueueFamily_ = i;
                caps_.apiVersion = props.apiVersion;
                caps_.maxSharedMemory = props.limits.maxComputeSharedMemorySize;
                caps_.deviceName = props.deviceName;
                found = true;
                break;
            }
        }
        if (found) break;
    }

    if (!found) {
        caps_.summary = "No Vulkan 1.1 Compute GPU";
        return false;
    }

    // Check VK_KHR_shader_float16_int8 extension + shaderFloat16 feature
    uint32_t extCount = 0;
    vkEnumerateDeviceExtensionProperties_(physDevice_, nullptr, &extCount, nullptr);
    std::vector<VkExtensionProperties> exts(extCount);
    vkEnumerateDeviceExtensionProperties_(physDevice_, nullptr, &extCount, exts.data());
    bool hasFp16Ext = false;
    for (const auto& e : exts) {
        if (std::strcmp(e.extensionName, VK_KHR_SHADER_FLOAT16_INT8_EXTENSION_NAME) == 0) {
            hasFp16Ext = true;
            break;
        }
    }

    VkPhysicalDeviceShaderFloat16Int8Features fp16Feat{};
    fp16Feat.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_FLOAT16_INT8_FEATURES;
    VkPhysicalDeviceFeatures2 feat2{};
    feat2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2;
    feat2.pNext = &fp16Feat;
    vkGetPhysicalDeviceFeatures2_(physDevice_, &feat2);

    bool enableFp16 = hasFp16Ext && (fp16Feat.shaderFloat16 == VK_TRUE);
    caps_.supportsFp16 = enableFp16;

    float queuePriority = 1.0f;
    VkDeviceQueueCreateInfo qci{};
    qci.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
    qci.queueFamilyIndex = computeQueueFamily_;
    qci.queueCount = 1;
    qci.pQueuePriorities = &queuePriority;

    VkPhysicalDeviceShaderFloat16Int8Features enableFp16Struct{};
    enableFp16Struct.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_FLOAT16_INT8_FEATURES;
    enableFp16Struct.shaderFloat16 = VK_TRUE;

    std::vector<const char*> enabledExts;
    if (enableFp16) {
        enabledExts.push_back(VK_KHR_SHADER_FLOAT16_INT8_EXTENSION_NAME);
    }

    VkDeviceCreateInfo dci{};
    dci.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
    dci.queueCreateInfoCount = 1;
    dci.pQueueCreateInfos = &qci;
    dci.enabledExtensionCount = static_cast<uint32_t>(enabledExts.size());
    dci.ppEnabledExtensionNames = enabledExts.empty() ? nullptr : enabledExts.data();
    dci.pNext = enableFp16 ? &enableFp16Struct : nullptr;

    if (vkCreateDevice_(physDevice_, &dci, nullptr, &device_) != VK_SUCCESS) {
        caps_.summary = "vkCreateDevice failed";
        return false;
    }

#define LOAD_DEV(fn)                                                              \
    fn##_ = reinterpret_cast<PFN_##fn>(vkGetDeviceProcAddr_(device_, #fn));       \
    if (!fn##_) {                                                                 \
        caps_.summary = "Missing " #fn;                                           \
        return false;                                                             \
    }

    LOAD_DEV(vkDestroyDevice);
    LOAD_DEV(vkGetDeviceQueue);
    LOAD_DEV(vkCreateCommandPool);
    LOAD_DEV(vkDestroyCommandPool);
    LOAD_DEV(vkAllocateCommandBuffers);
    LOAD_DEV(vkFreeCommandBuffers);
    LOAD_DEV(vkBeginCommandBuffer);
    LOAD_DEV(vkEndCommandBuffer);
    LOAD_DEV(vkResetCommandBuffer);
    LOAD_DEV(vkQueueSubmit);
    LOAD_DEV(vkCreateFence);
    LOAD_DEV(vkDestroyFence);
    LOAD_DEV(vkWaitForFences);
    LOAD_DEV(vkResetFences);
    LOAD_DEV(vkCreateBuffer);
    LOAD_DEV(vkDestroyBuffer);
    LOAD_DEV(vkGetBufferMemoryRequirements);
    LOAD_DEV(vkAllocateMemory);
    LOAD_DEV(vkFreeMemory);
    LOAD_DEV(vkBindBufferMemory);
    LOAD_DEV(vkMapMemory);
    LOAD_DEV(vkUnmapMemory);
    LOAD_DEV(vkCreateShaderModule);
    LOAD_DEV(vkDestroyShaderModule);
    LOAD_DEV(vkCreateDescriptorSetLayout);
    LOAD_DEV(vkDestroyDescriptorSetLayout);
    LOAD_DEV(vkCreateDescriptorPool);
    LOAD_DEV(vkDestroyDescriptorPool);
    LOAD_DEV(vkAllocateDescriptorSets);
    LOAD_DEV(vkFreeDescriptorSets);
    LOAD_DEV(vkUpdateDescriptorSets);
    LOAD_DEV(vkCreatePipelineLayout);
    LOAD_DEV(vkDestroyPipelineLayout);
    LOAD_DEV(vkCreateComputePipelines);
    LOAD_DEV(vkDestroyPipeline);
    LOAD_DEV(vkCmdBindPipeline);
    LOAD_DEV(vkCmdBindDescriptorSets);
    LOAD_DEV(vkCmdPushConstants);
    LOAD_DEV(vkCmdDispatch);
    LOAD_DEV(vkCmdPipelineBarrier);
#undef LOAD_DEV

    vkGetDeviceQueue_(device_, computeQueueFamily_, 0, &computeQueue_);

    VkCommandPoolCreateInfo cpci{};
    cpci.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
    cpci.queueFamilyIndex = computeQueueFamily_;
    cpci.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    if (vkCreateCommandPool_(device_, &cpci, nullptr, &cmdPool_) != VK_SUCCESS) {
        caps_.summary = "vkCreateCommandPool failed";
        return false;
    }

    VkDescriptorPoolSize poolSizes[2]{};
    poolSizes[0].type = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    poolSizes[0].descriptorCount = 16;
    poolSizes[1].type = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
    poolSizes[1].descriptorCount = 4;

    VkDescriptorPoolCreateInfo dpci{};
    dpci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
    dpci.flags = VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT;
    dpci.maxSets = 8;
    dpci.poolSizeCount = 2;
    dpci.pPoolSizes = poolSizes;
    if (vkCreateDescriptorPool_(device_, &dpci, nullptr, &descPool_) != VK_SUCCESS) {
        caps_.summary = "vkCreateDescriptorPool failed";
        return false;
    }

    VkFenceCreateInfo fci{};
    fci.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    if (vkCreateFence_(device_, &fci, nullptr, &fence_) != VK_SUCCESS) {
        caps_.summary = "vkCreateFence failed";
        return false;
    }

    // 1. FFT DescriptorSetLayout: binding 0 (in SSBO), binding 1 (out SSBO)
    VkDescriptorSetLayoutBinding fftBindings[2]{};
    fftBindings[0] = {0, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr};
    fftBindings[1] = {1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr};
    VkDescriptorSetLayoutCreateInfo fftDslCi{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO, nullptr, 0, 2, fftBindings};
    if (vkCreateDescriptorSetLayout_(device_, &fftDslCi, nullptr, &fftDsLayout_) != VK_SUCCESS) return false;
    if (!createComputePipeline(kFftRadix2Spv, kFftRadix2Spv_SIZE, fftDsLayout_, sizeof(FftPushConst),
                               fftPipeLayout_, fftPipeline_)) {
        caps_.summary = "FFT pipeline creation failed";
        return false;
    }

    // 2. PSF Multiply DescriptorSetLayout: binding 0 (in-place SSBO)
    VkDescriptorSetLayoutBinding psfBindings[1]{};
    psfBindings[0] = {0, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr};
    VkDescriptorSetLayoutCreateInfo psfDslCi{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO, nullptr, 0, 1, psfBindings};
    if (vkCreateDescriptorSetLayout_(device_, &psfDslCi, nullptr, &psfDsLayout_) != VK_SUCCESS) return false;
    const uint32_t* psfSpv = enableFp16 ? kHalationPsfMulFp16Spv : kHalationPsfMulFp32Spv;
    const size_t psfSpvSize = enableFp16 ? kHalationPsfMulFp16Spv_SIZE : kHalationPsfMulFp32Spv_SIZE;
    if (!createComputePipeline(psfSpv, psfSpvSize, psfDsLayout_, sizeof(PsfPushConst),
                               psfPipeLayout_, psfPipeline_)) {
        if (!createComputePipeline(kHalationPsfMulFp32Spv, kHalationPsfMulFp32Spv_SIZE,
                                   psfDsLayout_, sizeof(PsfPushConst), psfPipeLayout_, psfPipeline_)) {
            caps_.summary = "PSF pipeline creation failed";
            return false;
        }
    }

    // 3. Ultra Emulsion DescriptorSetLayout: 0=LinearIn, 1=HalationIn, 2=OutRgba8, 3=UBO
    VkDescriptorSetLayoutBinding emulBindings[4]{};
    emulBindings[0] = {0, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr};
    emulBindings[1] = {1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr};
    emulBindings[2] = {2, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr};
    emulBindings[3] = {3, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr};
    VkDescriptorSetLayoutCreateInfo emulDslCi{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO, nullptr, 0, 4, emulBindings};
    if (vkCreateDescriptorSetLayout_(device_, &emulDslCi, nullptr, &emulDsLayout_) != VK_SUCCESS) return false;

    const uint32_t* emulSpv = enableFp16 ? kUltraEmulsionFp16Spv : kUltraEmulsionFp32Spv;
    const size_t emulSpvSize = enableFp16 ? kUltraEmulsionFp16Spv_SIZE : kUltraEmulsionFp32Spv_SIZE;
    if (!createComputePipeline(emulSpv, emulSpvSize, emulDsLayout_, 0, emulPipeLayout_, emulPipeline_)) {
        if (enableFp16) {
            LOGI("FP16 pipeline rejected by driver, falling back to FP32 SPIR-V");
            caps_.supportsFp16 = false;
            if (!createComputePipeline(kUltraEmulsionFp32Spv, kUltraEmulsionFp32Spv_SIZE,
                                       emulDsLayout_, 0, emulPipeLayout_, emulPipeline_)) {
                caps_.summary = "Emulsion pipeline creation failed";
                return false;
            }
        } else {
            caps_.summary = "Emulsion pipeline creation failed";
            return false;
        }
    }

    // 4. Modules B & C: Ultra 32-64 Ray Sobol/R2 3D AgX Grain + DIR Eberhard Field (0=HalfIn, 1=HalfOut, 2=UBO)
    VkDescriptorSetLayoutBinding gdBindings[3]{};
    gdBindings[0] = {0, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr};
    gdBindings[1] = {1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr};
    gdBindings[2] = {2, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, 1, VK_SHADER_STAGE_COMPUTE_BIT, nullptr};
    VkDescriptorSetLayoutCreateInfo gdDslCi{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO, nullptr, 0, 3, gdBindings};
    if (vkCreateDescriptorSetLayout_(device_, &gdDslCi, nullptr, &grainDirDsLayout_) != VK_SUCCESS) return false;

    const uint32_t* gdSpv = caps_.supportsFp16 ? kUltraGrainDirFp16Spv : kUltraGrainDirFp32Spv;
    const size_t gdSpvSize = caps_.supportsFp16 ? kUltraGrainDirFp16Spv_SIZE : kUltraGrainDirFp32Spv_SIZE;
    if (!createComputePipeline(gdSpv, gdSpvSize, grainDirDsLayout_, 0, grainDirPipeLayout_, grainDirPipeline_)) {
        caps_.supportsFp16 = false;
        if (!createComputePipeline(kUltraGrainDirFp32Spv, kUltraGrainDirFp32Spv_SIZE,
                                   grainDirDsLayout_, 0, grainDirPipeLayout_, grainDirPipeline_)) {
            caps_.summary = "GrainDir pipeline creation failed";
            return false;
        }
    }

    char buf[256];
    std::snprintf(
        buf, sizeof(buf),
        "Vulkan %u.%u.%u · %s · %s",
        VK_VERSION_MAJOR(caps_.apiVersion),
        VK_VERSION_MINOR(caps_.apiVersion),
        VK_VERSION_PATCH(caps_.apiVersion),
        caps_.deviceName.c_str(),
        caps_.supportsFp16 ? "FP16 ✓" : "FP32"
    );
    caps_.summary = buf;
    caps_.available = true;
    LOGI("Initialized: %s (sharedMem=%u)", caps_.summary.c_str(), caps_.maxSharedMemory);
    return true;
}

uint32_t VulkanEngine::findMemoryType(uint32_t typeBits, VkMemoryPropertyFlags props) const {
    VkPhysicalDeviceMemoryProperties memProps{};
    vkGetPhysicalDeviceMemoryProperties_(physDevice_, &memProps);
    for (uint32_t i = 0; i < memProps.memoryTypeCount; ++i) {
        if ((typeBits & (1u << i)) && (memProps.memoryTypes[i].propertyFlags & props) == props) {
            return i;
        }
    }
    return UINT32_MAX;
}

bool VulkanEngine::createBuffer(VkDeviceSize size, VkBufferUsageFlags usage,
                                VkMemoryPropertyFlags props,
                                VkBuffer& outBuf, VkDeviceMemory& outMem) const {
    VkBufferCreateInfo bci{};
    bci.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
    bci.size = size;
    bci.usage = usage;
    bci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    if (vkCreateBuffer_(device_, &bci, nullptr, &outBuf) != VK_SUCCESS) return false;

    VkMemoryRequirements req{};
    vkGetBufferMemoryRequirements_(device_, outBuf, &req);

    uint32_t memType = findMemoryType(req.memoryTypeBits, props);
    if (memType == UINT32_MAX) {
        // Fallback to any HOST_VISIBLE memory
        memType = findMemoryType(req.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT);
    }
    if (memType == UINT32_MAX) {
        vkDestroyBuffer_(device_, outBuf, nullptr);
        outBuf = VK_NULL_HANDLE;
        return false;
    }

    VkMemoryAllocateInfo mai{};
    mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    mai.allocationSize = req.size;
    mai.memoryTypeIndex = memType;
    if (vkAllocateMemory_(device_, &mai, nullptr, &outMem) != VK_SUCCESS) {
        vkDestroyBuffer_(device_, outBuf, nullptr);
        outBuf = VK_NULL_HANDLE;
        return false;
    }
    vkBindBufferMemory_(device_, outBuf, outMem, 0);
    return true;
}

bool VulkanEngine::createComputePipeline(const uint32_t* spvCode, size_t spvBytes,
                                         VkDescriptorSetLayout dsLayout, uint32_t pushConstBytes,
                                         VkPipelineLayout& outLayout, VkPipeline& outPipeline) const {
    VkShaderModuleCreateInfo smci{};
    smci.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
    smci.codeSize = spvBytes;
    smci.pCode = spvCode;
    VkShaderModule mod = VK_NULL_HANDLE;
    if (vkCreateShaderModule_(device_, &smci, nullptr, &mod) != VK_SUCCESS) return false;

    VkPushConstantRange pcr{};
    pcr.stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
    pcr.offset = 0;
    pcr.size = pushConstBytes;

    VkPipelineLayoutCreateInfo plci{};
    plci.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
    plci.setLayoutCount = 1;
    plci.pSetLayouts = &dsLayout;
    if (pushConstBytes > 0) {
        plci.pushConstantRangeCount = 1;
        plci.pPushConstantRanges = &pcr;
    }
    if (vkCreatePipelineLayout_(device_, &plci, nullptr, &outLayout) != VK_SUCCESS) {
        vkDestroyShaderModule_(device_, mod, nullptr);
        return false;
    }

    VkComputePipelineCreateInfo cpci{};
    cpci.sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
    cpci.stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
    cpci.stage.stage = VK_SHADER_STAGE_COMPUTE_BIT;
    cpci.stage.module = mod;
    cpci.stage.pName = "main";
    cpci.layout = outLayout;

    VkResult res = vkCreateComputePipelines_(device_, VK_NULL_HANDLE, 1, &cpci, nullptr, &outPipeline);
    vkDestroyShaderModule_(device_, mod, nullptr);
    return res == VK_SUCCESS;
}

bool VulkanEngine::submitAndWait(VkCommandBuffer cmd) const {
    vkResetFences_(device_, 1, &fence_);
    VkSubmitInfo si{};
    si.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    si.commandBufferCount = 1;
    si.pCommandBuffers = &cmd;
    if (vkQueueSubmit_(computeQueue_, 1, &si, fence_) != VK_SUCCESS) return false;
    // 10 second timeout per batch (tiles take ~15-60ms each)
    return vkWaitForFences_(device_, 1, &fence_, VK_TRUE, 10ULL * 1000000000ULL) == VK_SUCCESS;
}

bool VulkanEngine::runUltraLab(
    const float* linearRgba,
    int width,
    int height,
    const UltraLabUniforms& baseParams,
    const HalationPsfConfig& psfCfg,
    uint32_t* outRgba8,
    const std::function<void(float)>& progressCb
) {
    std::lock_guard<std::mutex> lock(mu_);
    if (!probed_) {
        probed_ = true;
        initLocked();
    }
    if (!caps_.available || !linearRgba || !outRgba8 || width <= 0 || height <= 0) {
        return false;
    }

    const size_t pixelCount = static_cast<size_t>(width) * static_cast<size_t>(height);
    const VkDeviceSize linearBytes = pixelCount * 4 * sizeof(float);
    const VkDeviceSize outBytes = pixelCount * sizeof(uint32_t);
    const VkDeviceSize fftBytes = 512ULL * 512ULL * 3ULL * 2ULL * sizeof(float); // 6 MB complex RGB
    const VkDeviceSize uboBytes = sizeof(UltraLabUniforms);
    const VkMemoryPropertyFlags hostFlags =
        VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;

    VkBuffer linBuf = VK_NULL_HANDLE, halBufA = VK_NULL_HANDLE, halBufB = VK_NULL_HANDLE,
             outBuf = VK_NULL_HANDLE, uboBuf = VK_NULL_HANDLE;
    VkDeviceMemory linMem = VK_NULL_HANDLE, halMemA = VK_NULL_HANDLE, halMemB = VK_NULL_HANDLE,
                   outMem = VK_NULL_HANDLE, uboMem = VK_NULL_HANDLE;
    VkDescriptorSet dsFftAB = VK_NULL_HANDLE, dsFftBA = VK_NULL_HANDLE,
                    dsPsf = VK_NULL_HANDLE, dsEmul = VK_NULL_HANDLE;
    VkCommandBuffer cmd = VK_NULL_HANDLE;

    auto cleanup = [&]() {
        if (cmd != VK_NULL_HANDLE) vkFreeCommandBuffers_(device_, cmdPool_, 1, &cmd);
        VkDescriptorSet sets[4] = {dsFftAB, dsFftBA, dsPsf, dsEmul};
        for (auto s : sets) {
            if (s != VK_NULL_HANDLE) vkFreeDescriptorSets_(device_, descPool_, 1, &s);
        }
        auto freeBuf = [&](VkBuffer& b, VkDeviceMemory& m) {
            if (b != VK_NULL_HANDLE) vkDestroyBuffer_(device_, b, nullptr);
            if (m != VK_NULL_HANDLE) vkFreeMemory_(device_, m, nullptr);
            b = VK_NULL_HANDLE;
            m = VK_NULL_HANDLE;
        };
        freeBuf(linBuf, linMem);
        freeBuf(halBufA, halMemA);
        freeBuf(halBufB, halMemB);
        freeBuf(outBuf, outMem);
        freeBuf(uboBuf, uboMem);
    };

    if (!createBuffer(linearBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, hostFlags, linBuf, linMem) ||
        !createBuffer(fftBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, hostFlags, halBufA, halMemA) ||
        !createBuffer(fftBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, hostFlags, halBufB, halMemB) ||
        !createBuffer(outBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, hostFlags, outBuf, outMem) ||
        !createBuffer(uboBytes, VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, hostFlags, uboBuf, uboMem)) {
        LOGE("Failed to allocate Vulkan buffers for %dx%d", width, height);
        cleanup();
        return false;
    }

    // Upload linear RGBA float frame
    {
        void* mapped = nullptr;
        if (vkMapMemory_(device_, linMem, 0, linearBytes, 0, &mapped) != VK_SUCCESS) {
            cleanup();
            return false;
        }
        std::memcpy(mapped, linearRgba, static_cast<size_t>(linearBytes));
        vkUnmapMemory_(device_, linMem);
    }

    // Build 512x512 linear highlight field for 2D FFT halation (fast bilinear downsample)
    {
        void* mapped = nullptr;
        if (vkMapMemory_(device_, halMemA, 0, fftBytes, 0, &mapped) != VK_SUCCESS) {
            cleanup();
            return false;
        }
        auto* dst = static_cast<float*>(mapped);
        const float thresh = psfCfg.highlightThreshold;
        const float gain = baseParams.exposureGain;
        for (int y = 0; y < 512; ++y) {
            const int sy = std::min((y * height) / 512, height - 1);
            const float* row = linearRgba + static_cast<size_t>(sy) * width * 4;
            for (int x = 0; x < 512; ++x) {
                const int sx = std::min((x * width) / 512, width - 1);
                const float r = std::max(0.0f, row[sx * 4 + 0] * gain - thresh);
                const float g = std::max(0.0f, row[sx * 4 + 1] * gain - thresh);
                const float b = std::max(0.0f, row[sx * 4 + 2] * gain - thresh);
                const size_t base = (static_cast<size_t>(y) * 512 + x) * 6;
                dst[base + 0] = r; dst[base + 1] = 0.0f;
                dst[base + 2] = g; dst[base + 3] = 0.0f;
                dst[base + 4] = b; dst[base + 5] = 0.0f;
            }
        }
        vkUnmapMemory_(device_, halMemA);
    }

    // Allocate descriptor sets
    auto allocDs = [&](VkDescriptorSetLayout layout, VkDescriptorSet& outSet) -> bool {
        VkDescriptorSetAllocateInfo dsai{};
        dsai.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
        dsai.descriptorPool = descPool_;
        dsai.descriptorSetCount = 1;
        dsai.pSetLayouts = &layout;
        return vkAllocateDescriptorSets_(device_, &dsai, &outSet) == VK_SUCCESS;
    };
    if (!allocDs(fftDsLayout_, dsFftAB) || !allocDs(fftDsLayout_, dsFftBA) ||
        !allocDs(psfDsLayout_, dsPsf) || !allocDs(emulDsLayout_, dsEmul)) {
        cleanup();
        return false;
    }

    // Bind descriptor sets
    VkDescriptorBufferInfo biLin{linBuf, 0, linearBytes};
    VkDescriptorBufferInfo biHalA{halBufA, 0, fftBytes};
    VkDescriptorBufferInfo biHalB{halBufB, 0, fftBytes};
    VkDescriptorBufferInfo biOut{outBuf, 0, outBytes};
    VkDescriptorBufferInfo biUbo{uboBuf, 0, uboBytes};

    VkWriteDescriptorSet writes[9]{};
    // dsFftAB: A -> B
    writes[0] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsFftAB, 0, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, nullptr, &biHalA, nullptr};
    writes[1] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsFftAB, 1, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, nullptr, &biHalB, nullptr};
    // dsFftBA: B -> A
    writes[2] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsFftBA, 0, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, nullptr, &biHalB, nullptr};
    writes[3] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsFftBA, 1, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, nullptr, &biHalA, nullptr};
    // dsPsf: A in-place
    writes[4] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsPsf, 0, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, nullptr, &biHalA, nullptr};
    // dsEmul: lin, halA, out, ubo
    writes[5] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsEmul, 0, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, nullptr, &biLin, nullptr};
    writes[6] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsEmul, 1, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, nullptr, &biHalA, nullptr};
    writes[7] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsEmul, 2, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, nullptr, &biOut, nullptr};
    writes[8] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsEmul, 3, 0, 1, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, nullptr, &biUbo, nullptr};
    vkUpdateDescriptorSets_(device_, 9, writes, 0, nullptr);

    VkCommandBufferAllocateInfo cbai{};
    cbai.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    cbai.commandPool = cmdPool_;
    cbai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    cbai.commandBufferCount = 1;
    if (vkAllocateCommandBuffers_(device_, &cbai, &cmd) != VK_SUCCESS) {
        cleanup();
        return false;
    }

    auto computeBarrier = [&]() {
        VkMemoryBarrier mb{};
        mb.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER;
        mb.srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT;
        mb.dstAccessMask = VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT;
        vkCmdPipelineBarrier_(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                              VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                              0, 1, &mb, 0, nullptr, 0, nullptr);
    };

    // === PASS 1: 2D FFT -> Physical PSF Multiply -> 2D IFFT ===
    VkCommandBufferBeginInfo cbbi{};
    cbbi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
    cbbi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    vkBeginCommandBuffer_(cmd, &cbbi);

    // 1a. Forward Horizontal FFT (A -> B)
    FftPushConst fftPc{0, 1.0f, 1.0f, 0};
    vkCmdBindPipeline_(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, fftPipeline_);
    vkCmdBindDescriptorSets_(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, fftPipeLayout_, 0, 1, &dsFftAB, 0, nullptr);
    vkCmdPushConstants_(cmd, fftPipeLayout_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(fftPc), &fftPc);
    vkCmdDispatch_(cmd, 512, 1, 1);
    computeBarrier();

    // 1b. Forward Vertical FFT (B -> A)
    fftPc = {1, 1.0f, 1.0f, 0};
    vkCmdBindDescriptorSets_(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, fftPipeLayout_, 0, 1, &dsFftBA, 0, nullptr);
    vkCmdPushConstants_(cmd, fftPipeLayout_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(fftPc), &fftPc);
    vkCmdDispatch_(cmd, 512, 1, 1);
    computeBarrier();

    // 1c. Physical Film Substrate PSF Multiply (A in-place)
    PsfPushConst psfPc{
        psfCfg.halationRadius,
        psfCfg.turbidityRadius,
        psfCfg.redWeight,
        psfCfg.greenWeight,
        psfCfg.blueWeight,
        static_cast<float>(width) / static_cast<float>(height)
    };
    vkCmdBindPipeline_(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, psfPipeline_);
    vkCmdBindDescriptorSets_(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, psfPipeLayout_, 0, 1, &dsPsf, 0, nullptr);
    vkCmdPushConstants_(cmd, psfPipeLayout_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(psfPc), &psfPc);
    vkCmdDispatch_(cmd, 32, 32, 1); // 512/16 = 32
    computeBarrier();

    // 1d. Inverse Horizontal IFFT (A -> B)
    fftPc = {0, -1.0f, 1.0f / 512.0f, 0};
    vkCmdBindPipeline_(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, fftPipeline_);
    vkCmdBindDescriptorSets_(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, fftPipeLayout_, 0, 1, &dsFftAB, 0, nullptr);
    vkCmdPushConstants_(cmd, fftPipeLayout_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(fftPc), &fftPc);
    vkCmdDispatch_(cmd, 512, 1, 1);
    computeBarrier();

    // 1e. Inverse Vertical IFFT (B -> A)
    fftPc = {1, -1.0f, 1.0f / 512.0f, 0};
    vkCmdBindDescriptorSets_(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, fftPipeLayout_, 0, 1, &dsFftBA, 0, nullptr);
    vkCmdPushConstants_(cmd, fftPipeLayout_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(fftPc), &fftPc);
    vkCmdDispatch_(cmd, 512, 1, 1);

    vkEndCommandBuffer_(cmd);
    if (!submitAndWait(cmd)) {
        LOGE("FFT Halation pass failed");
        cleanup();
        return false;
    }
    if (progressCb) progressCb(0.15f);

    // === PASS 2: Tiled 32-64 Ray Quasi-Monte-Carlo Silver-Halide Emulsion ===
    constexpr int TILE = 512;
    const int tilesX = (width + TILE - 1) / TILE;
    const int tilesY = (height + TILE - 1) / TILE;
    const int totalTiles = tilesX * tilesY;
    int doneTiles = 0;

    void* uboMapped = nullptr;
    if (vkMapMemory_(device_, uboMem, 0, uboBytes, 0, &uboMapped) != VK_SUCCESS) {
        cleanup();
        return false;
    }

    for (int ty = 0; ty < tilesY; ++ty) {
        for (int tx = 0; tx < tilesX; ++tx) {
            const int originX = tx * TILE;
            const int originY = ty * TILE;
            const int tileW = std::min(TILE, width - originX);
            const int tileH = std::min(TILE, height - originY);

            UltraLabUniforms tileParams = baseParams;
            tileParams.width = width;
            tileParams.height = height;
            tileParams.tileX = originX;
            tileParams.tileY = originY;
            std::memcpy(uboMapped, &tileParams, sizeof(tileParams));

            vkResetCommandBuffer_(cmd, 0);
            vkBeginCommandBuffer_(cmd, &cbbi);
            vkCmdBindPipeline_(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, emulPipeline_);
            vkCmdBindDescriptorSets_(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, emulPipeLayout_, 0, 1, &dsEmul, 0, nullptr);
            vkCmdDispatch_(cmd, (tileW + 15) / 16, (tileH + 15) / 16, 1);
            vkEndCommandBuffer_(cmd);

            if (!submitAndWait(cmd)) {
                vkUnmapMemory_(device_, uboMem);
                LOGE("Emulsion tile (%d,%d) failed", tx, ty);
                cleanup();
                return false;
            }
            ++doneTiles;
            if (progressCb) {
                progressCb(0.15f + 0.80f * (static_cast<float>(doneTiles) / static_cast<float>(totalTiles)));
            }
        }
    }
    vkUnmapMemory_(device_, uboMem);

    // Read back RGBA8 output
    {
        void* mapped = nullptr;
        if (vkMapMemory_(device_, outMem, 0, outBytes, 0, &mapped) != VK_SUCCESS) {
            cleanup();
            return false;
        }
        std::memcpy(outRgba8, mapped, static_cast<size_t>(outBytes));
        vkUnmapMemory_(device_, outMem);
    }

    cleanup();
    if (progressCb) progressCb(1.0f);
    return true;
}

bool VulkanEngine::runFftHalation(
    float* rgba512InOut,
    float aspect,
    const HalationPsfConfig& psfCfg
) {
    std::lock_guard<std::mutex> lock(mu_);
    if (!probed_) {
        probed_ = true;
        initLocked();
    }
    if (!caps_.available || !rgba512InOut) return false;

    const VkDeviceSize fftBytes = 512ULL * 512ULL * 3ULL * 2ULL * sizeof(float);
    const VkMemoryPropertyFlags hostFlags =
        VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;

    VkBuffer halBufA = VK_NULL_HANDLE, halBufB = VK_NULL_HANDLE;
    VkDeviceMemory halMemA = VK_NULL_HANDLE, halMemB = VK_NULL_HANDLE;
    VkDescriptorSet dsFftAB = VK_NULL_HANDLE, dsFftBA = VK_NULL_HANDLE, dsPsf = VK_NULL_HANDLE;
    VkCommandBuffer cmd = VK_NULL_HANDLE;

    auto cleanup = [&]() {
        if (cmd != VK_NULL_HANDLE) vkFreeCommandBuffers_(device_, cmdPool_, 1, &cmd);
        VkDescriptorSet sets[3] = {dsFftAB, dsFftBA, dsPsf};
        for (auto s : sets) {
            if (s != VK_NULL_HANDLE) vkFreeDescriptorSets_(device_, descPool_, 1, &s);
        }
        auto freeBuf = [&](VkBuffer& b, VkDeviceMemory& m) {
            if (b != VK_NULL_HANDLE) vkDestroyBuffer_(device_, b, nullptr);
            if (m != VK_NULL_HANDLE) vkFreeMemory_(device_, m, nullptr);
            b = VK_NULL_HANDLE; m = VK_NULL_HANDLE;
        };
        freeBuf(halBufA, halMemA);
        freeBuf(halBufB, halMemB);
    };

    if (!createBuffer(fftBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, hostFlags, halBufA, halMemA) ||
        !createBuffer(fftBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, hostFlags, halBufB, halMemB)) {
        cleanup();
        return false;
    }

    // Pack RGBA32F -> complex RGB (real, 0)
    {
        void* mapped = nullptr;
        if (vkMapMemory_(device_, halMemA, 0, fftBytes, 0, &mapped) != VK_SUCCESS) {
            cleanup();
            return false;
        }
        auto* dst = static_cast<float*>(mapped);
        for (size_t i = 0; i < 512ULL * 512ULL; ++i) {
            dst[i * 6 + 0] = std::max(0.0f, rgba512InOut[i * 4 + 0]); dst[i * 6 + 1] = 0.0f;
            dst[i * 6 + 2] = std::max(0.0f, rgba512InOut[i * 4 + 1]); dst[i * 6 + 3] = 0.0f;
            dst[i * 6 + 4] = std::max(0.0f, rgba512InOut[i * 4 + 2]); dst[i * 6 + 5] = 0.0f;
        }
        vkUnmapMemory_(device_, halMemA);
    }

    auto allocDs = [&](VkDescriptorSetLayout layout, VkDescriptorSet& outSet) -> bool {
        VkDescriptorSetAllocateInfo dsai{};
        dsai.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
        dsai.descriptorPool = descPool_;
        dsai.descriptorSetCount = 1;
        dsai.pSetLayouts = &layout;
        return vkAllocateDescriptorSets_(device_, &dsai, &outSet) == VK_SUCCESS;
    };
    if (!allocDs(fftDsLayout_, dsFftAB) || !allocDs(fftDsLayout_, dsFftBA) || !allocDs(psfDsLayout_, dsPsf)) {
        cleanup();
        return false;
    }

    VkDescriptorBufferInfo biHalA{halBufA, 0, fftBytes};
    VkDescriptorBufferInfo biHalB{halBufB, 0, fftBytes};
    VkWriteDescriptorSet writes[5]{};
    writes[0] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsFftAB, 0, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, nullptr, &biHalA, nullptr};
    writes[1] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsFftAB, 1, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, nullptr, &biHalB, nullptr};
    writes[2] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsFftBA, 0, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, nullptr, &biHalB, nullptr};
    writes[3] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsFftBA, 1, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, nullptr, &biHalA, nullptr};
    writes[4] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, dsPsf, 0, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, nullptr, &biHalA, nullptr};
    vkUpdateDescriptorSets_(device_, 5, writes, 0, nullptr);

    VkCommandBufferAllocateInfo cbai{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, nullptr, cmdPool_, VK_COMMAND_BUFFER_LEVEL_PRIMARY, 1};
    if (vkAllocateCommandBuffers_(device_, &cbai, &cmd) != VK_SUCCESS) {
        cleanup();
        return false;
    }

    auto computeBarrier = [&]() {
        VkMemoryBarrier mb{VK_STRUCTURE_TYPE_MEMORY_BARRIER, nullptr, VK_ACCESS_SHADER_WRITE_BIT,
                           VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT};
        vkCmdPipelineBarrier_(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                              0, 1, &mb, 0, nullptr, 0, nullptr);
    };

    VkCommandBufferBeginInfo cbbi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO, nullptr, VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT, nullptr};
    vkBeginCommandBuffer_(cmd, &cbbi);

    FftPushConst fftPc{0, 1.0f, 1.0f, 0};
    vkCmdBindPipeline_(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, fftPipeline_);
    vkCmdBindDescriptorSets_(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, fftPipeLayout_, 0, 1, &dsFftAB, 0, nullptr);
    vkCmdPushConstants_(cmd, fftPipeLayout_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(fftPc), &fftPc);
    vkCmdDispatch_(cmd, 512, 1, 1);
    computeBarrier();

    fftPc = {1, 1.0f, 1.0f, 0};
    vkCmdBindDescriptorSets_(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, fftPipeLayout_, 0, 1, &dsFftBA, 0, nullptr);
    vkCmdPushConstants_(cmd, fftPipeLayout_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(fftPc), &fftPc);
    vkCmdDispatch_(cmd, 512, 1, 1);
    computeBarrier();

    PsfPushConst psfPc{psfCfg.halationRadius, psfCfg.turbidityRadius, psfCfg.redWeight, psfCfg.greenWeight, psfCfg.blueWeight, aspect};
    vkCmdBindPipeline_(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, psfPipeline_);
    vkCmdBindDescriptorSets_(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, psfPipeLayout_, 0, 1, &dsPsf, 0, nullptr);
    vkCmdPushConstants_(cmd, psfPipeLayout_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(psfPc), &psfPc);
    vkCmdDispatch_(cmd, 32, 32, 1);
    computeBarrier();

    fftPc = {0, -1.0f, 1.0f / 512.0f, 0};
    vkCmdBindPipeline_(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, fftPipeline_);
    vkCmdBindDescriptorSets_(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, fftPipeLayout_, 0, 1, &dsFftAB, 0, nullptr);
    vkCmdPushConstants_(cmd, fftPipeLayout_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(fftPc), &fftPc);
    vkCmdDispatch_(cmd, 512, 1, 1);
    computeBarrier();

    fftPc = {1, -1.0f, 1.0f / 512.0f, 0};
    vkCmdBindDescriptorSets_(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, fftPipeLayout_, 0, 1, &dsFftBA, 0, nullptr);
    vkCmdPushConstants_(cmd, fftPipeLayout_, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof(fftPc), &fftPc);
    vkCmdDispatch_(cmd, 512, 1, 1);

    vkEndCommandBuffer_(cmd);
    if (!submitAndWait(cmd)) {
        cleanup();
        return false;
    }

    // Unpack complex real part -> RGBA32F
    {
        void* mapped = nullptr;
        if (vkMapMemory_(device_, halMemA, 0, fftBytes, 0, &mapped) != VK_SUCCESS) {
            cleanup();
            return false;
        }
        const auto* src = static_cast<const float*>(mapped);
        for (size_t i = 0; i < 512ULL * 512ULL; ++i) {
            rgba512InOut[i * 4 + 0] = std::max(0.0f, src[i * 6 + 0]);
            rgba512InOut[i * 4 + 1] = std::max(0.0f, src[i * 6 + 2]);
            rgba512InOut[i * 4 + 2] = std::max(0.0f, src[i * 6 + 4]);
            rgba512InOut[i * 4 + 3] = 1.0f;
        }
        vkUnmapMemory_(device_, halMemA);
    }

    cleanup();
    return true;
}

bool VulkanEngine::runUltraGrainDirField(
    const void* inRgba16f,
    int width,
    int height,
    const GrainDirUniforms& baseParams,
    void* outRgba16f,
    const std::function<void(float)>& progressCb
) {
    std::lock_guard<std::mutex> lock(mu_);
    if (!probed_) {
        probed_ = true;
        initLocked();
    }
    if (!caps_.available || !inRgba16f || !outRgba16f || width <= 0 || height <= 0) {
        return false;
    }

    const size_t pixelCount = static_cast<size_t>(width) * static_cast<size_t>(height);
    const VkDeviceSize halfBytes = pixelCount * 8ULL; // RGBA16F = 4 * 2 = 8 bytes/px
    const VkDeviceSize uboBytes = sizeof(GrainDirUniforms);
    const VkMemoryPropertyFlags hostFlags =
        VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;

    VkBuffer inBuf = VK_NULL_HANDLE, outBuf = VK_NULL_HANDLE, uboBuf = VK_NULL_HANDLE;
    VkDeviceMemory inMem = VK_NULL_HANDLE, outMem = VK_NULL_HANDLE, uboMem = VK_NULL_HANDLE;
    VkDescriptorSet ds = VK_NULL_HANDLE;
    VkCommandBuffer cmd = VK_NULL_HANDLE;

    auto cleanup = [&]() {
        if (cmd != VK_NULL_HANDLE) vkFreeCommandBuffers_(device_, cmdPool_, 1, &cmd);
        if (ds != VK_NULL_HANDLE) vkFreeDescriptorSets_(device_, descPool_, 1, &ds);
        auto freeBuf = [&](VkBuffer& b, VkDeviceMemory& m) {
            if (b != VK_NULL_HANDLE) vkDestroyBuffer_(device_, b, nullptr);
            if (m != VK_NULL_HANDLE) vkFreeMemory_(device_, m, nullptr);
            b = VK_NULL_HANDLE; m = VK_NULL_HANDLE;
        };
        freeBuf(inBuf, inMem);
        freeBuf(outBuf, outMem);
        freeBuf(uboBuf, uboMem);
    };

    if (!createBuffer(halfBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, hostFlags, inBuf, inMem) ||
        !createBuffer(halfBytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, hostFlags, outBuf, outMem) ||
        !createBuffer(uboBytes, VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, hostFlags, uboBuf, uboMem)) {
        LOGE("Failed to allocate RGBA16F Vulkan buffers for %dx%d", width, height);
        cleanup();
        return false;
    }

    {
        void* mapped = nullptr;
        if (vkMapMemory_(device_, inMem, 0, halfBytes, 0, &mapped) != VK_SUCCESS) {
            cleanup();
            return false;
        }
        std::memcpy(mapped, inRgba16f, static_cast<size_t>(halfBytes));
        vkUnmapMemory_(device_, inMem);
    }

    VkDescriptorSetAllocateInfo dsai{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO, nullptr, descPool_, 1, &grainDirDsLayout_};
    if (vkAllocateDescriptorSets_(device_, &dsai, &ds) != VK_SUCCESS) {
        cleanup();
        return false;
    }

    VkDescriptorBufferInfo biIn{inBuf, 0, halfBytes};
    VkDescriptorBufferInfo biOut{outBuf, 0, halfBytes};
    VkDescriptorBufferInfo biUbo{uboBuf, 0, uboBytes};
    VkWriteDescriptorSet writes[3]{};
    writes[0] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, ds, 0, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, nullptr, &biIn, nullptr};
    writes[1] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, ds, 1, 0, 1, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, nullptr, &biOut, nullptr};
    writes[2] = {VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, nullptr, ds, 2, 0, 1, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, nullptr, &biUbo, nullptr};
    vkUpdateDescriptorSets_(device_, 3, writes, 0, nullptr);

    VkCommandBufferAllocateInfo cbai{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, nullptr, cmdPool_, VK_COMMAND_BUFFER_LEVEL_PRIMARY, 1};
    if (vkAllocateCommandBuffers_(device_, &cbai, &cmd) != VK_SUCCESS) {
        cleanup();
        return false;
    }

    void* uboMapped = nullptr;
    if (vkMapMemory_(device_, uboMem, 0, uboBytes, 0, &uboMapped) != VK_SUCCESS) {
        cleanup();
        return false;
    }

    constexpr int TILE = 512;
    const int tilesX = (width + TILE - 1) / TILE;
    const int tilesY = (height + TILE - 1) / TILE;
    const int totalTiles = tilesX * tilesY;
    int doneTiles = 0;

    VkCommandBufferBeginInfo cbbi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO, nullptr, VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT, nullptr};

    for (int ty = 0; ty < tilesY; ++ty) {
        for (int tx = 0; tx < tilesX; ++tx) {
            const int originX = tx * TILE;
            const int originY = ty * TILE;
            const int tileW = std::min(TILE, width - originX);
            const int tileH = std::min(TILE, height - originY);

            GrainDirUniforms tileParams = baseParams;
            tileParams.width = width;
            tileParams.height = height;
            tileParams.tileX = originX;
            tileParams.tileY = originY;
            std::memcpy(uboMapped, &tileParams, sizeof(tileParams));

            vkResetCommandBuffer_(cmd, 0);
            vkBeginCommandBuffer_(cmd, &cbbi);
            vkCmdBindPipeline_(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, grainDirPipeline_);
            vkCmdBindDescriptorSets_(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, grainDirPipeLayout_, 0, 1, &ds, 0, nullptr);
            vkCmdDispatch_(cmd, (tileW + 15) / 16, (tileH + 15) / 16, 1);
            vkEndCommandBuffer_(cmd);

            if (!submitAndWait(cmd)) {
                vkUnmapMemory_(device_, uboMem);
                LOGE("GrainDir tile (%d,%d) failed", tx, ty);
                cleanup();
                return false;
            }
            ++doneTiles;
            if (progressCb) {
                progressCb(static_cast<float>(doneTiles) / static_cast<float>(totalTiles));
            }
        }
    }
    vkUnmapMemory_(device_, uboMem);

    {
        void* mapped = nullptr;
        if (vkMapMemory_(device_, outMem, 0, halfBytes, 0, &mapped) != VK_SUCCESS) {
            cleanup();
            return false;
        }
        std::memcpy(outRgba16f, mapped, static_cast<size_t>(halfBytes));
        vkUnmapMemory_(device_, outMem);
    }

    cleanup();
    return true;
}

void VulkanEngine::shutdown() {
    std::lock_guard<std::mutex> lock(mu_);
    if (device_ != VK_NULL_HANDLE) {
        if (grainDirPipeline_) vkDestroyPipeline_(device_, grainDirPipeline_, nullptr);
        if (grainDirPipeLayout_) vkDestroyPipelineLayout_(device_, grainDirPipeLayout_, nullptr);
        if (grainDirDsLayout_) vkDestroyDescriptorSetLayout_(device_, grainDirDsLayout_, nullptr);
        if (emulPipeline_) vkDestroyPipeline_(device_, emulPipeline_, nullptr);
        if (emulPipeLayout_) vkDestroyPipelineLayout_(device_, emulPipeLayout_, nullptr);
        if (emulDsLayout_) vkDestroyDescriptorSetLayout_(device_, emulDsLayout_, nullptr);
        if (psfPipeline_) vkDestroyPipeline_(device_, psfPipeline_, nullptr);
        if (psfPipeLayout_) vkDestroyPipelineLayout_(device_, psfPipeLayout_, nullptr);
        if (psfDsLayout_) vkDestroyDescriptorSetLayout_(device_, psfDsLayout_, nullptr);
        if (fftPipeline_) vkDestroyPipeline_(device_, fftPipeline_, nullptr);
        if (fftPipeLayout_) vkDestroyPipelineLayout_(device_, fftPipeLayout_, nullptr);
        if (fftDsLayout_) vkDestroyDescriptorSetLayout_(device_, fftDsLayout_, nullptr);
        if (fence_) vkDestroyFence_(device_, fence_, nullptr);
        if (descPool_) vkDestroyDescriptorPool_(device_, descPool_, nullptr);
        if (cmdPool_) vkDestroyCommandPool_(device_, cmdPool_, nullptr);
        vkDestroyDevice_(device_, nullptr);
        device_ = VK_NULL_HANDLE;
    }
    if (vkInstance_ != VK_NULL_HANDLE) {
        vkDestroyInstance_(vkInstance_, nullptr);
        vkInstance_ = VK_NULL_HANDLE;
    }
    if (libHandle_) {
        dlclose(libHandle_);
        libHandle_ = nullptr;
    }
    caps_ = VulkanCaps{};
    probed_ = false;
}

} // namespace silverlab
