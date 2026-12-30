// 作者：极昼D (Adapted for HuaweiPods-ColorOS)
// 把耳机 2B59 IMU 上报从 HID 中断通道接进 HVS。
//
// FreeClip2 的空间音频四元数不是走 SPP 1101，而是作为一条未在 HID 描述符里
// 声明的输入报告（report id 0x2B）从 HID Interrupt（PSM 0x0013）上报。
// Android 蓝牙栈在 bta_hh_data_act -> bta_hh_co_data 把报告交给 UHID 之前，
// 这里能直接看到 data = 2B 59 01 04 <order> 02 10 <quat>，解析后写入 HVS。
#ifndef L2HC_HVS_HID_HOOK_H
#define L2HC_HVS_HID_HOOK_H

#include "codec_plugin.h"

namespace l2hc {
namespace hvs_hid {

// 返回挂钩是否安装成功。每个进程调用一次是安全的。
bool install(const port::StackApi& stack);

// 返回是否成功安装了 incoming HID resume 根因修复挂钩。
bool is_root_installed();

// 设置 HVS 目标耳机的蓝牙地址（6 字节 bdaddr[0..5]）；传 nullptr 清除。
void set_target_addr(const uint8_t addr[6]);

// 消费一次 HID 通道的 order==-1 异常事件（返回 true 表示自上次消费后有新异常）。
bool take_order_abnormal();
uint32_t frame_count();
int64_t ms_since_last_frame();

}  // namespace hvs_hid
}  // namespace l2hc

#endif  // L2HC_HVS_HID_HOOK_H
