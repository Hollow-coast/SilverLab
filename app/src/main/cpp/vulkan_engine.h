#pragma once
#include <cstddef>

#include <cstdint>
#include <functional>
#include <mutex>
#include <string>
#include <vulkan/vulkan.h>

namespace silverlab {

struct alignas(16) UltraLabUniforms {
    int32_t width;
    int32_t height;
    int32_t tileX;
    int32_t tileY;

    int32_t rayCount;
    int32_t isMonochrome;
    int32_t isSlide;
    int32_t isNegativeOutput;

    float exposureGain;
    float pushPullStops;
    float grainStrength;
    float grainScale;

    float halationStrength;
    float dirStrength;
    float vintageLens;
    float colorTempShift;

    float gammaRGB[4];         // xyz = gamma R,G,B; w = Dmax
    float dminRGB[4];          // xyz = Dmin R,G,B; w = shoulderSoftness
    float scannerGainRGB[4];   // xyz = scanner gain; w = scannerContrast
    float scannerShadowRGB[4]; // xyz = shadow tint; w = saturation
};

struct alignas(16) GrainDirUniforms {
    int32_t width;
    int32_t height;
    int32_t tileX;
    int32_t tileY;

    int32_t rayCount;
    int32_t isMonochrome;
    int32_t reserved[2];
    float grid[4];  // film origin and pixel footprint in cells
    float model[4]; // amplitude, clumping, Dmin, measured density span
    alignas(16) float rms48Phases[32]; // V1 packed vec4[8], offset 64
    int32_t rms48PhaseVersion; // 0 = fixed historical phases
    int32_t rms48Padding[3];
};
static_assert(offsetof(GrainDirUniforms, grid) == 32, "GrainDir legacy prefix");
static_assert(offsetof(GrainDirUniforms, rms48Phases) == 64, "RMS48 Vk std140 phase offset");
static_assert(offsetof(GrainDirUniforms, rms48PhaseVersion) == 192, "RMS48 Vk std140 phase version");
static_assert(sizeof(GrainDirUniforms) == 208, "GrainDir Vk std140 ABI");

struct HalationPsfConfig {
    float halationRadius;
    float turbidityRadius;
    float redWeight;
    float greenWeight;
    float blueWeight;
    float highlightThreshold;
};

struct VulkanCaps {
    bool available = false;
    bool supportsFp16 = false;
    uint32_t apiVersion = 0;
    uint32_t maxSharedMemory = 0;
    std::string deviceName;
    std::string summary;
};

class VulkanEngine {
public:
    static VulkanEngine& instance();

    VulkanCaps probe();

    bool runUltraLab(
        const float* linearRgba,
        int width,
        int height,
        const UltraLabUniforms& baseParams,
        const HalationPsfConfig& psfCfg,
        uint32_t* outRgba8,
        const std::function<void(float)>& progressCb
    );

    // Runs 512x512 2D Radix-2 FFT -> Physical Lorentzian PSF Multiply -> 2D IFFT in-place on an RGBA32F buffer.
    // Used by FilmGpuEngine for 100% gamma/color-identical WYSIWYG HQ rendering with physical FFT halation.
    bool runFftHalation(
        float* rgba512InOut,
        float aspect,
        const HalationPsfConfig& psfCfg
    );

    // Modules B & C: Tiled 32-64 ray Sobol/R2 3D AgX crystal + shared-memory DIR Eberhard field in RGBA16F.
    bool runUltraGrainDirField(
        const void* inRgba16f,
        int width,
        int height,
        const GrainDirUniforms& baseParams,
        void* outRgba16f,
        const std::function<void(float)>& progressCb
    );

    void shutdown();

private:
    VulkanEngine() = default;
    ~VulkanEngine();

    bool initLocked();
    uint32_t findMemoryType(uint32_t typeBits, VkMemoryPropertyFlags props) const;
    bool createBuffer(VkDeviceSize size, VkBufferUsageFlags usage,
                      VkMemoryPropertyFlags props, VkBuffer& outBuf, VkDeviceMemory& outMem) const;
    bool createComputePipeline(const uint32_t* spvCode, size_t spvBytes,
                               VkDescriptorSetLayout dsLayout, uint32_t pushConstBytes,
                               VkPipelineLayout& outLayout, VkPipeline& outPipeline) const;
    bool submitAndWait(VkCommandBuffer cmd) const;

    std::mutex mu_;
    bool probed_ = false;
    VulkanCaps caps_;

    void* libHandle_ = nullptr;
    VkInstance vkInstance_ = VK_NULL_HANDLE;
    VkPhysicalDevice physDevice_ = VK_NULL_HANDLE;
    VkDevice device_ = VK_NULL_HANDLE;
    VkQueue computeQueue_ = VK_NULL_HANDLE;
    uint32_t computeQueueFamily_ = 0;
    VkCommandPool cmdPool_ = VK_NULL_HANDLE;
    VkDescriptorPool descPool_ = VK_NULL_HANDLE;
    VkFence fence_ = VK_NULL_HANDLE;

    VkDescriptorSetLayout fftDsLayout_ = VK_NULL_HANDLE;
    VkPipelineLayout fftPipeLayout_ = VK_NULL_HANDLE;
    VkPipeline fftPipeline_ = VK_NULL_HANDLE;

    VkDescriptorSetLayout psfDsLayout_ = VK_NULL_HANDLE;
    VkPipelineLayout psfPipeLayout_ = VK_NULL_HANDLE;
    VkPipeline psfPipeline_ = VK_NULL_HANDLE;

    VkDescriptorSetLayout emulDsLayout_ = VK_NULL_HANDLE;
    VkPipelineLayout emulPipeLayout_ = VK_NULL_HANDLE;
    VkPipeline emulPipeline_ = VK_NULL_HANDLE;

    VkDescriptorSetLayout grainDirDsLayout_ = VK_NULL_HANDLE;
    VkPipelineLayout grainDirPipeLayout_ = VK_NULL_HANDLE;
    VkPipeline grainDirPipeline_ = VK_NULL_HANDLE;

    // Dynamically loaded Vulkan entry points
    PFN_vkGetInstanceProcAddr vkGetInstanceProcAddr_ = nullptr;
    PFN_vkCreateInstance vkCreateInstance_ = nullptr;
    PFN_vkDestroyInstance vkDestroyInstance_ = nullptr;
    PFN_vkEnumeratePhysicalDevices vkEnumeratePhysicalDevices_ = nullptr;
    PFN_vkGetPhysicalDeviceProperties vkGetPhysicalDeviceProperties_ = nullptr;
    PFN_vkGetPhysicalDeviceFeatures2 vkGetPhysicalDeviceFeatures2_ = nullptr;
    PFN_vkGetPhysicalDeviceMemoryProperties vkGetPhysicalDeviceMemoryProperties_ = nullptr;
    PFN_vkGetPhysicalDeviceQueueFamilyProperties vkGetPhysicalDeviceQueueFamilyProperties_ = nullptr;
    PFN_vkEnumerateDeviceExtensionProperties vkEnumerateDeviceExtensionProperties_ = nullptr;
    PFN_vkCreateDevice vkCreateDevice_ = nullptr;
    PFN_vkGetDeviceProcAddr vkGetDeviceProcAddr_ = nullptr;

    PFN_vkDestroyDevice vkDestroyDevice_ = nullptr;
    PFN_vkGetDeviceQueue vkGetDeviceQueue_ = nullptr;
    PFN_vkCreateCommandPool vkCreateCommandPool_ = nullptr;
    PFN_vkDestroyCommandPool vkDestroyCommandPool_ = nullptr;
    PFN_vkAllocateCommandBuffers vkAllocateCommandBuffers_ = nullptr;
    PFN_vkFreeCommandBuffers vkFreeCommandBuffers_ = nullptr;
    PFN_vkBeginCommandBuffer vkBeginCommandBuffer_ = nullptr;
    PFN_vkEndCommandBuffer vkEndCommandBuffer_ = nullptr;
    PFN_vkResetCommandBuffer vkResetCommandBuffer_ = nullptr;
    PFN_vkQueueSubmit vkQueueSubmit_ = nullptr;
    PFN_vkCreateFence vkCreateFence_ = nullptr;
    PFN_vkDestroyFence vkDestroyFence_ = nullptr;
    PFN_vkWaitForFences vkWaitForFences_ = nullptr;
    PFN_vkResetFences vkResetFences_ = nullptr;

    PFN_vkCreateBuffer vkCreateBuffer_ = nullptr;
    PFN_vkDestroyBuffer vkDestroyBuffer_ = nullptr;
    PFN_vkGetBufferMemoryRequirements vkGetBufferMemoryRequirements_ = nullptr;
    PFN_vkAllocateMemory vkAllocateMemory_ = nullptr;
    PFN_vkFreeMemory vkFreeMemory_ = nullptr;
    PFN_vkBindBufferMemory vkBindBufferMemory_ = nullptr;
    PFN_vkMapMemory vkMapMemory_ = nullptr;
    PFN_vkUnmapMemory vkUnmapMemory_ = nullptr;

    PFN_vkCreateShaderModule vkCreateShaderModule_ = nullptr;
    PFN_vkDestroyShaderModule vkDestroyShaderModule_ = nullptr;
    PFN_vkCreateDescriptorSetLayout vkCreateDescriptorSetLayout_ = nullptr;
    PFN_vkDestroyDescriptorSetLayout vkDestroyDescriptorSetLayout_ = nullptr;
    PFN_vkCreateDescriptorPool vkCreateDescriptorPool_ = nullptr;
    PFN_vkDestroyDescriptorPool vkDestroyDescriptorPool_ = nullptr;
    PFN_vkAllocateDescriptorSets vkAllocateDescriptorSets_ = nullptr;
    PFN_vkFreeDescriptorSets vkFreeDescriptorSets_ = nullptr;
    PFN_vkUpdateDescriptorSets vkUpdateDescriptorSets_ = nullptr;
    PFN_vkCreatePipelineLayout vkCreatePipelineLayout_ = nullptr;
    PFN_vkDestroyPipelineLayout vkDestroyPipelineLayout_ = nullptr;
    PFN_vkCreateComputePipelines vkCreateComputePipelines_ = nullptr;
    PFN_vkDestroyPipeline vkDestroyPipeline_ = nullptr;

    PFN_vkCmdBindPipeline vkCmdBindPipeline_ = nullptr;
    PFN_vkCmdBindDescriptorSets vkCmdBindDescriptorSets_ = nullptr;
    PFN_vkCmdPushConstants vkCmdPushConstants_ = nullptr;
    PFN_vkCmdDispatch vkCmdDispatch_ = nullptr;
    PFN_vkCmdPipelineBarrier vkCmdPipelineBarrier_ = nullptr;
};

} // namespace silverlab
