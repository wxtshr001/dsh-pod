#include "phonehw_plugin.h"

#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <vulkan/vulkan.h>

#include "shader_spv.h"

enum { VALUE_COUNT = 64 };
#define BUFFER_SIZE ((VkDeviceSize)(VALUE_COUNT * sizeof(uint32_t)))

static int report(const PhoneHost *host, char *output, unsigned capacity, const char *message) {
    if (output && capacity)
        snprintf(output, (size_t)capacity, "%s", message);
    if (host && host->log)
        host->log(message);
    return 1;
}

static uint32_t find_memory_type(VkPhysicalDevice physical, uint32_t type_bits, bool *coherent) {
    VkPhysicalDeviceMemoryProperties properties;
    vkGetPhysicalDeviceMemoryProperties(physical, &properties);
    uint32_t visible = UINT32_MAX;
    for (uint32_t i = 0; i < properties.memoryTypeCount; ++i) {
        VkMemoryPropertyFlags flags = properties.memoryTypes[i].propertyFlags;
        if (!(type_bits & (UINT32_C(1) << i)) || !(flags & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT))
            continue;
        if (flags & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) {
            *coherent = true;
            return i;
        }
        visible = i;
    }
    *coherent = false;
    return visible;
}

static bool select_adreno_device(VkInstance instance, VkPhysicalDevice *physical,
                                uint32_t *queue_family, char *device_name,
                                size_t device_name_size) {
    uint32_t count = 0;
    if (vkEnumeratePhysicalDevices(instance, &count, NULL) != VK_SUCCESS || count == 0)
        return false;

    VkPhysicalDevice *devices = (VkPhysicalDevice *)calloc(count, sizeof(*devices));
    if (!devices)
        return false;
    if (vkEnumeratePhysicalDevices(instance, &count, devices) != VK_SUCCESS) {
        free(devices);
        return false;
    }

    bool found = false;
    for (uint32_t i = 0; i < count && !found; ++i) {
        VkPhysicalDeviceDriverProperties driver = {
            .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES,
        };
        VkPhysicalDeviceProperties2 properties = {
            .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2,
            .pNext = &driver,
        };
        vkGetPhysicalDeviceProperties2(devices[i], &properties);
        const VkPhysicalDeviceProperties *props = &properties.properties;
        if (props->vendorID != 0x5143 ||
            driver.driverID != VK_DRIVER_ID_QUALCOMM_PROPRIETARY ||
            props->deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU)
            continue;

        uint32_t queue_count = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(devices[i], &queue_count, NULL);
        if (!queue_count)
            continue;
        VkQueueFamilyProperties *queues =
            (VkQueueFamilyProperties *)calloc(queue_count, sizeof(*queues));
        if (!queues)
            break;
        vkGetPhysicalDeviceQueueFamilyProperties(devices[i], &queue_count, queues);
        for (uint32_t q = 0; q < queue_count; ++q) {
            if (queues[q].queueCount && (queues[q].queueFlags & VK_QUEUE_COMPUTE_BIT)) {
                *physical = devices[i];
                *queue_family = q;
                snprintf(device_name, device_name_size, "%s", props->deviceName);
                found = true;
                break;
            }
        }
        free(queues);
    }

    free(devices);
    return found;
}

int phonehw_call(const PhoneHost *host, const char *input, char *output, unsigned capacity) {
    (void)input;
    if (output && capacity)
        output[0] = '\0';
    if (!host || !host->log || !output || capacity == 0)
        return report(host, output, capacity, "gpu: invalid host or output");
    if (host->abi != PHONEHW_PLUGIN_ABI)
        return report(host, output, capacity, "gpu: incompatible host ABI");

    int status = 1;
    VkResult vk_status = VK_SUCCESS;
    VkInstance instance = VK_NULL_HANDLE;
    VkDevice device = VK_NULL_HANDLE;
    VkBuffer buffer = VK_NULL_HANDLE;
    VkDeviceMemory memory = VK_NULL_HANDLE;
    VkDescriptorSetLayout set_layout = VK_NULL_HANDLE;
    VkDescriptorPool descriptor_pool = VK_NULL_HANDLE;
    VkPipelineLayout pipeline_layout = VK_NULL_HANDLE;
    VkShaderModule shader = VK_NULL_HANDLE;
    VkPipeline pipeline = VK_NULL_HANDLE;
    VkCommandPool command_pool = VK_NULL_HANDLE;
    VkFence fence = VK_NULL_HANDLE;
    void *mapped = NULL;
    bool coherent = false;
    bool submitted = false;
    char message[128] = "gpu: Vulkan compute failed";

    const VkApplicationInfo application = {
        .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO,
        .pApplicationName = "phonehw-gpu-test",
        .apiVersion = VK_API_VERSION_1_2,
    };
    const VkInstanceCreateInfo instance_info = {
        .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
        .pApplicationInfo = &application,
    };
    vk_status = vkCreateInstance(&instance_info, NULL, &instance);
    if (vk_status != VK_SUCCESS)
        goto vk_failure;

    VkPhysicalDevice physical = VK_NULL_HANDLE;
    uint32_t queue_family = UINT32_MAX;
    char device_name[VK_MAX_PHYSICAL_DEVICE_NAME_SIZE] = {0};
    if (!select_adreno_device(instance, &physical, &queue_family, device_name,
                              sizeof(device_name))) {
        snprintf(message, sizeof(message), "gpu: no Qualcomm Adreno Vulkan compute queue");
        goto cleanup;
    }

    const float priority = 1.0f;
    const VkDeviceQueueCreateInfo queue_info = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = queue_family,
        .queueCount = 1,
        .pQueuePriorities = &priority,
    };
    const VkDeviceCreateInfo device_info = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .queueCreateInfoCount = 1,
        .pQueueCreateInfos = &queue_info,
    };
    vk_status = vkCreateDevice(physical, &device_info, NULL, &device);
    if (vk_status != VK_SUCCESS)
        goto vk_failure;

    VkQueue queue = VK_NULL_HANDLE;
    vkGetDeviceQueue(device, queue_family, 0, &queue);
    const VkBufferCreateInfo buffer_info = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
        .size = BUFFER_SIZE,
        .usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
    };
    vk_status = vkCreateBuffer(device, &buffer_info, NULL, &buffer);
    if (vk_status != VK_SUCCESS)
        goto vk_failure;

    VkMemoryRequirements requirements;
    vkGetBufferMemoryRequirements(device, buffer, &requirements);
    uint32_t memory_type = find_memory_type(physical, requirements.memoryTypeBits, &coherent);
    if (memory_type == UINT32_MAX) {
        snprintf(message, sizeof(message), "gpu: no host-visible buffer memory");
        goto cleanup;
    }
    const VkMemoryAllocateInfo memory_info = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .allocationSize = requirements.size,
        .memoryTypeIndex = memory_type,
    };
    vk_status = vkAllocateMemory(device, &memory_info, NULL, &memory);
    if (vk_status != VK_SUCCESS)
        goto vk_failure;
    vk_status = vkBindBufferMemory(device, buffer, memory, 0);
    if (vk_status != VK_SUCCESS)
        goto vk_failure;
    vk_status = vkMapMemory(device, memory, 0, VK_WHOLE_SIZE, 0, &mapped);
    if (vk_status != VK_SUCCESS)
        goto vk_failure;
    memset(mapped, 0, (size_t)BUFFER_SIZE);
    const VkMappedMemoryRange range = {
        .sType = VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE,
        .memory = memory,
        .size = VK_WHOLE_SIZE,
    };
    if (!coherent) {
        vk_status = vkFlushMappedMemoryRanges(device, 1, &range);
        if (vk_status != VK_SUCCESS)
            goto vk_failure;
    }

    const VkDescriptorSetLayoutBinding binding = {
        .binding = 0,
        .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
        .descriptorCount = 1,
        .stageFlags = VK_SHADER_STAGE_COMPUTE_BIT,
    };
    const VkDescriptorSetLayoutCreateInfo set_layout_info = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
        .bindingCount = 1,
        .pBindings = &binding,
    };
    vk_status = vkCreateDescriptorSetLayout(device, &set_layout_info, NULL, &set_layout);
    if (vk_status != VK_SUCCESS)
        goto vk_failure;

    const VkDescriptorPoolSize pool_size = {
        .type = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
        .descriptorCount = 1,
    };
    const VkDescriptorPoolCreateInfo pool_info = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,
        .maxSets = 1,
        .poolSizeCount = 1,
        .pPoolSizes = &pool_size,
    };
    vk_status = vkCreateDescriptorPool(device, &pool_info, NULL, &descriptor_pool);
    if (vk_status != VK_SUCCESS)
        goto vk_failure;

    const VkDescriptorSetAllocateInfo set_info = {
        .sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
        .descriptorPool = descriptor_pool,
        .descriptorSetCount = 1,
        .pSetLayouts = &set_layout,
    };
    VkDescriptorSet set = VK_NULL_HANDLE;
    vk_status = vkAllocateDescriptorSets(device, &set_info, &set);
    if (vk_status != VK_SUCCESS)
        goto vk_failure;
    const VkDescriptorBufferInfo descriptor_buffer = {
        .buffer = buffer,
        .range = BUFFER_SIZE,
    };
    const VkWriteDescriptorSet write = {
        .sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET,
        .dstSet = set,
        .descriptorCount = 1,
        .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
        .pBufferInfo = &descriptor_buffer,
    };
    vkUpdateDescriptorSets(device, 1, &write, 0, NULL);

    const VkPipelineLayoutCreateInfo pipeline_layout_info = {
        .sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO,
        .setLayoutCount = 1,
        .pSetLayouts = &set_layout,
    };
    vk_status = vkCreatePipelineLayout(device, &pipeline_layout_info, NULL, &pipeline_layout);
    if (vk_status != VK_SUCCESS)
        goto vk_failure;
    const VkShaderModuleCreateInfo shader_info = {
        .sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO,
        .codeSize = sizeof(gpu_shader_spv),
        .pCode = gpu_shader_spv,
    };
    vk_status = vkCreateShaderModule(device, &shader_info, NULL, &shader);
    if (vk_status != VK_SUCCESS)
        goto vk_failure;
    const VkComputePipelineCreateInfo pipeline_info = {
        .sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO,
        .layout = pipeline_layout,
        .stage = {
            .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO,
            .stage = VK_SHADER_STAGE_COMPUTE_BIT,
            .module = shader,
            .pName = "main",
        },
    };
    vk_status = vkCreateComputePipelines(device, VK_NULL_HANDLE, 1, &pipeline_info, NULL,
                                         &pipeline);
    if (vk_status != VK_SUCCESS)
        goto vk_failure;

    const VkCommandPoolCreateInfo command_pool_info = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .queueFamilyIndex = queue_family,
    };
    vk_status = vkCreateCommandPool(device, &command_pool_info, NULL, &command_pool);
    if (vk_status != VK_SUCCESS)
        goto vk_failure;
    const VkCommandBufferAllocateInfo command_info = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = command_pool,
        .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY,
        .commandBufferCount = 1,
    };
    VkCommandBuffer command = VK_NULL_HANDLE;
    vk_status = vkAllocateCommandBuffers(device, &command_info, &command);
    if (vk_status != VK_SUCCESS)
        goto vk_failure;
    const VkCommandBufferBeginInfo begin_info = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
        .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
    };
    vk_status = vkBeginCommandBuffer(command, &begin_info);
    if (vk_status != VK_SUCCESS)
        goto vk_failure;
    vkCmdBindPipeline(command, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
    vkCmdBindDescriptorSets(command, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline_layout,
                            0, 1, &set, 0, NULL);
    vkCmdDispatch(command, 1, 1, 1);
    const VkMemoryBarrier barrier = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT,
        .dstAccessMask = VK_ACCESS_HOST_READ_BIT,
    };
    vkCmdPipelineBarrier(command, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                         VK_PIPELINE_STAGE_HOST_BIT, 0, 1, &barrier, 0, NULL, 0, NULL);
    vk_status = vkEndCommandBuffer(command);
    if (vk_status != VK_SUCCESS)
        goto vk_failure;

    const VkFenceCreateInfo fence_info = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
    vk_status = vkCreateFence(device, &fence_info, NULL, &fence);
    if (vk_status != VK_SUCCESS)
        goto vk_failure;
    const VkSubmitInfo submit = {
        .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
        .commandBufferCount = 1,
        .pCommandBuffers = &command,
    };
    vk_status = vkQueueSubmit(queue, 1, &submit, fence);
    if (vk_status != VK_SUCCESS)
        goto vk_failure;
    submitted = true;
    vk_status = vkWaitForFences(device, 1, &fence, VK_TRUE, UINT64_C(10000000000));
    if (vk_status != VK_SUCCESS)
        goto vk_failure;
    submitted = false;
    if (!coherent) {
        vk_status = vkInvalidateMappedMemoryRanges(device, 1, &range);
        if (vk_status != VK_SUCCESS)
            goto vk_failure;
    }

    const uint32_t *values = (const uint32_t *)mapped;
    for (uint32_t i = 0; i < VALUE_COUNT; ++i) {
        uint32_t expected = UINT32_C(0x51a4c0de) ^ i;
        if (values[i] != expected) {
            snprintf(message, sizeof(message), "gpu: mismatch at %u", i);
            goto cleanup;
        }
    }
    snprintf(message, sizeof(message), "gpu: %.40s %d/%d", device_name,
             VALUE_COUNT, VALUE_COUNT);
    status = 0;
    goto cleanup;

vk_failure:
    snprintf(message, sizeof(message), "gpu: Vulkan error %d", (int)vk_status);
cleanup:
    if (device != VK_NULL_HANDLE) {
        if (submitted)
            vkDeviceWaitIdle(device);
        if (mapped)
            vkUnmapMemory(device, memory);
        if (fence != VK_NULL_HANDLE)
            vkDestroyFence(device, fence, NULL);
        if (command_pool != VK_NULL_HANDLE)
            vkDestroyCommandPool(device, command_pool, NULL);
        if (pipeline != VK_NULL_HANDLE)
            vkDestroyPipeline(device, pipeline, NULL);
        if (shader != VK_NULL_HANDLE)
            vkDestroyShaderModule(device, shader, NULL);
        if (pipeline_layout != VK_NULL_HANDLE)
            vkDestroyPipelineLayout(device, pipeline_layout, NULL);
        if (descriptor_pool != VK_NULL_HANDLE)
            vkDestroyDescriptorPool(device, descriptor_pool, NULL);
        if (set_layout != VK_NULL_HANDLE)
            vkDestroyDescriptorSetLayout(device, set_layout, NULL);
        if (buffer != VK_NULL_HANDLE)
            vkDestroyBuffer(device, buffer, NULL);
        if (memory != VK_NULL_HANDLE)
            vkFreeMemory(device, memory, NULL);
        vkDestroyDevice(device, NULL);
    }
    if (instance != VK_NULL_HANDLE)
        vkDestroyInstance(instance, NULL);
    if (capacity)
        snprintf(output, (size_t)capacity, "%s", message);
    if (host->log)
        host->log(message);
    return status;
}
