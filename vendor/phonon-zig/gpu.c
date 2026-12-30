#include <errno.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <vulkan/vulkan.h>
#define VK(call)                                                               \
  do {                                                                         \
    VkResult status = (call);                                                  \
    if (status != VK_SUCCESS) {                                                \
      fprintf(stderr, "%s failed: %d\n", #call, status);                       \
      exit(4);                                                                 \
    }                                                                          \
  } while (0)
#define INFO(kind) .sType = VK_STRUCTURE_TYPE_##kind
enum {
  GPU_BASE = 4800512,
  GPU_END = 236912640,
  GPU_SIZE = GPU_END - GPU_BASE,
  X = GPU_SIZE,
  SIZE = 2 * 1024 * 1024,
  Y = X + SIZE,
  TOTAL = Y + SIZE
};
static VkInstance instance;
static VkDevice dev;
static VkQueue queue;
static VkBuffer buffer;
static VkDeviceMemory memory;
static VkDescriptorSetLayout layout;
static VkDescriptorPool pool;
static VkDescriptorSet set;
static VkPipelineLayout pl;
static VkPipeline pipe_gpu;
static VkCommandPool commands;
static VkCommandBuffer cmd;
static VkFence fence;
static unsigned char *mapped;
enum { tile = 8 };

static void pread_exact(int fd, unsigned char *dst, size_t len, off_t offset) {
  size_t done = 0;
  while (done < len) {
    ssize_t n = pread(fd, dst + done, len - done, offset + (off_t)done);
    if (n < 0) {
      if (errno == EINTR)
        continue;
      exit(1);
    }
    if (n == 0)
      exit(1);
    done += (size_t)n;
  }
}

static void init_memory(VkPhysicalDevice gpu, int weights_fd) {
  VkBufferCreateInfo bi = {INFO(BUFFER_CREATE_INFO), .size = TOTAL,
                           .usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT};
  VK(vkCreateBuffer(dev, &bi, NULL, &buffer));
  VkMemoryRequirements req;
  vkGetBufferMemoryRequirements(dev, buffer, &req);
  VkPhysicalDeviceMemoryProperties mp;
  vkGetPhysicalDeviceMemoryProperties(gpu, &mp);
  unsigned i = 0, flags = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT |
                          VK_MEMORY_PROPERTY_HOST_COHERENT_BIT |
                          VK_MEMORY_PROPERTY_HOST_CACHED_BIT;
  for (; i < mp.memoryTypeCount; i++)
    if ((req.memoryTypeBits & (1u << i)) &&
        (mp.memoryTypes[i].propertyFlags & flags) == flags)
      break;
  if (i == mp.memoryTypeCount)
    exit(5);
  VkMemoryAllocateInfo ai = {INFO(MEMORY_ALLOCATE_INFO),
                             .allocationSize = req.size, .memoryTypeIndex = i};
  VK(vkAllocateMemory(dev, &ai, NULL, &memory));
  VK(vkBindBufferMemory(dev, buffer, memory, 0));
  VK(vkMapMemory(dev, memory, 0, TOTAL, 0, (void **)&mapped));
  pread_exact(weights_fd, mapped, GPU_SIZE, GPU_BASE);
  memset(mapped + X, 0, SIZE);
  VkDescriptorSetLayoutBinding bindings[3];
  for (unsigned j = 0; j < 3; j++)
    bindings[j] =
        (VkDescriptorSetLayoutBinding){j, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 1,
                                       VK_SHADER_STAGE_COMPUTE_BIT, NULL};
  VkDescriptorSetLayoutCreateInfo li = {INFO(DESCRIPTOR_SET_LAYOUT_CREATE_INFO),
                                        .bindingCount = 3,
                                        .pBindings = bindings};
  VK(vkCreateDescriptorSetLayout(dev, &li, NULL, &layout));
  VkDescriptorPoolSize ps = {VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, 3};
  VkDescriptorPoolCreateInfo pi = {INFO(DESCRIPTOR_POOL_CREATE_INFO),
                                   .maxSets = 1, .poolSizeCount = 1,
                                   .pPoolSizes = &ps};
  VK(vkCreateDescriptorPool(dev, &pi, NULL, &pool));
  VkDescriptorSetAllocateInfo di = {
      INFO(DESCRIPTOR_SET_ALLOCATE_INFO), .descriptorPool = pool,
      .descriptorSetCount = 1, .pSetLayouts = &layout};
  VK(vkAllocateDescriptorSets(dev, &di, &set));
  VkDescriptorBufferInfo ranges[] = {
      {buffer, 0, GPU_SIZE}, {buffer, X, SIZE}, {buffer, Y, SIZE}};
  VkWriteDescriptorSet write = {
      INFO(WRITE_DESCRIPTOR_SET), .dstSet = set, .descriptorCount = 3,
      .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
      .pBufferInfo = ranges};
  vkUpdateDescriptorSets(dev, 1, &write, 0, NULL);
}
static void init_pipeline(void) {
  static const uint32_t code[] = {
#include "linear.inc"
  };
  VkShaderModule module;
  VkShaderModuleCreateInfo sm = {INFO(SHADER_MODULE_CREATE_INFO),
                                 .codeSize = sizeof(code), .pCode = code};
  VK(vkCreateShaderModule(dev, &sm, NULL, &module));
  VkPushConstantRange range = {VK_SHADER_STAGE_COMPUTE_BIT, 0, 28};
  VkPipelineLayoutCreateInfo li = {INFO(PIPELINE_LAYOUT_CREATE_INFO),
                                   .setLayoutCount = 1, .pSetLayouts = &layout,
                                   .pushConstantRangeCount = 1,
                                   .pPushConstantRanges = &range};
  VK(vkCreatePipelineLayout(dev, &li, NULL, &pl));
  VkComputePipelineCreateInfo ci = {
      INFO(COMPUTE_PIPELINE_CREATE_INFO), .layout = pl,
      .stage = {INFO(PIPELINE_SHADER_STAGE_CREATE_INFO),
                .stage = VK_SHADER_STAGE_COMPUTE_BIT, .module = module,
                .pName = "main"}};
  VK(vkCreateComputePipelines(dev, VK_NULL_HANDLE, 1, &ci, NULL, &pipe_gpu));
  vkDestroyShaderModule(dev, module, NULL);
}
void gpu_init(int weights_fd) {
  VkInstanceCreateInfo info = {INFO(INSTANCE_CREATE_INFO)};
  VK(vkCreateInstance(&info, NULL, &instance));
  VkPhysicalDevice gpu;
  uint32_t count = 1;
  VK(vkEnumeratePhysicalDevices(instance, &count, &gpu));
  if (!count)
    exit(5);
  VkPhysicalDeviceProperties props;
  vkGetPhysicalDeviceProperties(gpu, &props);
  if (props.limits.maxStorageBufferRange < GPU_SIZE)
    exit(5);
  vkGetPhysicalDeviceQueueFamilyProperties(gpu, &count, NULL);
  VkQueueFamilyProperties families[count];
  vkGetPhysicalDeviceQueueFamilyProperties(gpu, &count, families);
  unsigned family = 0;
  while (family < count &&
         !(families[family].queueFlags & VK_QUEUE_COMPUTE_BIT))
    family++;
  if (family == count)
    exit(5);
  float priority = 1;
  VkDeviceQueueCreateInfo qi = {INFO(DEVICE_QUEUE_CREATE_INFO),
                                .queueFamilyIndex = family, .queueCount = 1,
                                .pQueuePriorities = &priority};
  VkDeviceCreateInfo di = {INFO(DEVICE_CREATE_INFO), .queueCreateInfoCount = 1,
                           .pQueueCreateInfos = &qi};
  VK(vkCreateDevice(gpu, &di, NULL, &dev));
  vkGetDeviceQueue(dev, family, 0, &queue);
  init_memory(gpu, weights_fd);
  init_pipeline();
  VkCommandPoolCreateInfo ci = {
      INFO(COMMAND_POOL_CREATE_INFO),
      .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT,
      .queueFamilyIndex = family};
  VK(vkCreateCommandPool(dev, &ci, NULL, &commands));
  VkCommandBufferAllocateInfo ai = {INFO(COMMAND_BUFFER_ALLOCATE_INFO),
                                    .commandPool = commands,
                                    .commandBufferCount = 1};
  VK(vkAllocateCommandBuffers(dev, &ai, &cmd));
  VkFenceCreateInfo fi = {INFO(FENCE_CREATE_INFO)};
  VK(vkCreateFence(dev, &fi, NULL, &fence));
}
bool android_linear(const size_t *off, const float *x, float *y, size_t rows,
                    size_t k, size_t n) {
  if (!dev)
    return false;
  if ((rows + tile - 1) * k * 4 > SIZE || rows * n * 4 > SIZE || n % 16)
    exit(6);
  if (off[0] < GPU_BASE || off[1] < off[0] || off[2] < off[1] ||
      off[3] < off[2] || off[3] + n * 4 > GPU_END)
    exit(6);
  memcpy(mapped + X, x, rows * k * 4);
  uint32_t args[] = {
      (uint32_t)((off[0] - GPU_BASE) / 4),
      (uint32_t)((off[1] - GPU_BASE) / 4),
      (uint32_t)((off[2] - GPU_BASE) / 4),
      (uint32_t)((off[3] - GPU_BASE) / 4),
      (uint32_t)rows,
      (uint32_t)k,
      (uint32_t)n,
  };
  VkCommandBufferBeginInfo begin = {
      INFO(COMMAND_BUFFER_BEGIN_INFO),
      .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT};
  VK(vkBeginCommandBuffer(cmd, &begin));
  vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipe_gpu);
  vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pl, 0, 1, &set,
                          0, NULL);
  vkCmdPushConstants(cmd, pl, VK_SHADER_STAGE_COMPUTE_BIT, 0, sizeof args,
                     args);
  vkCmdDispatch(cmd, (n + 255) / 256, (rows + tile - 1) / tile, 1);
  VkMemoryBarrier barrier = {INFO(MEMORY_BARRIER),
                             .srcAccessMask = VK_ACCESS_SHADER_WRITE_BIT,
                             .dstAccessMask = VK_ACCESS_HOST_READ_BIT};
  vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                       VK_PIPELINE_STAGE_HOST_BIT, 0, 1, &barrier, 0, NULL, 0,
                       NULL);
  VK(vkEndCommandBuffer(cmd));
  VkSubmitInfo submit = {INFO(SUBMIT_INFO), .commandBufferCount = 1,
                         .pCommandBuffers = &cmd};
  VK(vkQueueSubmit(queue, 1, &submit, fence));
  VK(vkWaitForFences(dev, 1, &fence, VK_TRUE, 10000000000ULL));
  VK(vkResetFences(dev, 1, &fence));
  memcpy(y, mapped + Y, rows * n * 4);
  return true;
}
void gpu_close(void) {
  if (!dev)
    return;
  vkDestroyFence(dev, fence, NULL);
  vkDestroyCommandPool(dev, commands, NULL);
  vkDestroyPipeline(dev, pipe_gpu, NULL);
  vkDestroyPipelineLayout(dev, pl, NULL);
  vkDestroyDescriptorPool(dev, pool, NULL);
  vkDestroyDescriptorSetLayout(dev, layout, NULL);
  vkUnmapMemory(dev, memory);
  vkDestroyBuffer(dev, buffer, NULL);
  vkFreeMemory(dev, memory, NULL);
  vkDestroyDevice(dev, NULL);
  vkDestroyInstance(instance, NULL);
  dev = VK_NULL_HANDLE;
}
