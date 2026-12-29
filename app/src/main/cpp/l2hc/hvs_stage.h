// 作者：极昼D (Adapted for HuaweiPods-ColorOS, B1 external-only HVS assets)
// 华为高清空间音频 HVS 1.5 薄封装（libaudio_hvs_1_5.so）。
// 只做三件事：加载外置 HVA 库/资产、按 256 帧块调用 AudioHvsApply、维护 24-bit PCM FIFO。
// 运行在 com.android.bluetooth 的 L2HC 2.0 编码器 PCM 路径上，不依赖 libhvsprocessing/HgsAudioEffect。
#pragma once

#include <stddef.h>
#include <stdint.h>

namespace l2hc {
namespace hvs {

// 总开关：关闭时完全旁路，不加载库/资产，不影响现有 L2HC 2.0。
void set_enabled(bool enabled);
bool enabled();
// fail-closed 故障码/名称与当前资产来源（0=无，1=外置）；供 JNI/UI 诊断。
int fault();
const char* fault_name();
int source();

// 仅探测外置目录 /data/misc/bluetooth/libaudio_hvs_1_5.so + /data/misc/bluetooth/hvs 完整性。
// 不需要 g_enabled==true；未初始化时更新 g_fault/g_source 供 UI 显示。
bool probe_external_assets();

// 释放已加载的 HVS 库/资产缓存，重新探测外置资产；若当前处于 enabled 则立即重初始化。
bool reload();

// HVS 模式：1=跟随耳机 IMU，2=固定（identity 四元数）。
void set_mode(int mode);
int mode();

// 房间配置：0..24（userRoomMode + 5 * wearingIndex）。
void set_room(int room);
int room();

// 耳机 IMU 上报的 HVS 四元数（w,x,y,z），仅 mode=1 时生效。
void set_quaternion(float w, float x, float y, float z);

// L2HC 编码会话开始/结束：清空 FIFO，必要时延迟加载 HVS。
void begin_stream(uint32_t sample_rate);
void end_stream();
// 暂停后重新 Follow（官方 >=1900ms 归零条件）时调用，记录诊断状态。
bool recenter();
void mark_follow_ack();

// 处理一个 L2HC 编码 PCM 块（packed 24-bit 立体声，本版只支持 48 kHz）。
// 返回 true 时 out 为 HVS 输出；false 表示旁路，调用方应继续使用输入 PCM。
bool process_24bit(const uint8_t* in, uint8_t* out, size_t frames, uint32_t sample_rate);

}  // namespace hvs
}  // namespace l2hc
