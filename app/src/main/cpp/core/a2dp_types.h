#pragma once

#include <stddef.h>
#include <stdint.h>

namespace port {

// Android 17 (ColorOS 17 / OPLUS QTI) Bluetooth stack types.

struct BtHdr {
    uint16_t event;
    uint16_t len;
    uint16_t offset;
    uint16_t layer_specific;
};
static_assert(sizeof(BtHdr) == 8);

using Allocate = void* (*)(size_t);
using Read = uint32_t (*)(uint8_t*, uint32_t);
using Enqueue = bool (*)(BtHdr*, size_t, uint32_t);

struct PeerParams {
    bool is_edr;
    bool supports_3mbps;
    uint16_t mtu;
};
static_assert(sizeof(PeerParams) == 4);
static_assert(offsetof(PeerParams, mtu) == 2);

struct EncoderInterface {
    void (*init)(const PeerParams*, void* codec, Read, Enqueue);
    void (*cleanup)();
    void (*feeding_reset)();
    void (*feeding_flush)();
    uint64_t (*interval_ms)();
    int (*effective_frame_size)();
    void (*send_frames)(uint64_t);
    void (*set_transmit_queue_length)(size_t);
};
static_assert(sizeof(EncoderInterface) == 8 * sizeof(void*));

// A2dpCodecConfig virtual function order verified on PLK110 ColorOS 17 (12 slots).
// OPLUS added slots [5..7]: setAbrBlacklist, setHdtStatus, setOplusLosslessStatus.
struct CodecTable {
    void (*destroy)(void*);
    void (*delete_object)(void*);
    int32_t (*bitrate)(const void*);
    bool (*rtp_marker)(const void*);
    bool (*uses_offload_extension)(const void*);
    void (*set_abr_blacklist)(void*, uint8_t);
    void (*set_hdt_status)(void*, bool);
    void (*set_oplus_lossless_status)(void*, bool);
    uint8_t (*select)(void*, const uint8_t*, bool, uint8_t*);
    bool (*peer_capability)(void*, const uint8_t*);
    bool (*init)(void*);
    void (*debug)(void*, int32_t);
};
static_assert(sizeof(CodecTable) == 12 * sizeof(void*));

// MediaTek Android 17 (vivo X300 OriginOS 7 / mt6993) inserts four vendor virtual methods at
// slots [5..8]: setLdacAbrBlacklist, setLhdcAbrBlacklist, setHdtStatus, setCoexState,
// shifting select/peer_capability/init/debug to slots [9..12].
struct CodecTableMtk {
    void (*destroy)(void*);
    void (*delete_object)(void*);
    int32_t (*bitrate)(const void*);
    bool (*rtp_marker)(const void*);
    bool (*uses_offload_extension)(const void*);
    void (*set_ldac_abr_blacklist)(void*, uint8_t);
    void (*set_lhdc_abr_blacklist)(void*, uint8_t);
    void (*set_hdt_status)(void*, bool);
    void (*set_coex_state)(void*, const bool*);
    uint8_t (*select)(void*, const uint8_t*, bool, uint8_t*);
    bool (*peer_capability)(void*, const uint8_t*);
    bool (*init)(void*);
    void (*debug)(void*, int32_t);
};
static_assert(sizeof(CodecTableMtk) == 13 * sizeof(void*));

enum class StackProfile {
    kColorOs17 = 0,  // PLK110 ColorOS 17 (12-slot vtable, 45B CIE, 0x268 object, slot 17)
    kMtkApi37 = 1,   // vivo X300 OriginOS 7 MTK Android 17 (13-slot vtable, 20B CIE, 0x1f8 object, slot 5)
};

struct CodecLayout {
    StackProfile profile;
    size_t codec_info_size;
    size_t object_size;
    size_t current;
    bool has_capability;
    size_t capability;
    size_t local;
    size_t selectable;
    size_t user;
    size_t ota;
    size_t peer_capability;
    size_t peer_config;
    size_t is_source;
    size_t scb_ccb_offset;
    bool mtk_vtable;
};

constexpr CodecLayout kColorOs17Layout{
    StackProfile::kColorOs17,
    45,     // AVDT_CODEC_SIZE on ColorOS 17
    0x268,  // sizeof(A2dpCodecConfigExt) on ColorOS 17
    0x38,   // current_config_
    true,
    0x78,   // ota_capability_ block on ColorOS 17
    0xb8,   // local_capability_
    0xf8,   // selectable_capability_
    0x138,  // user_config_
    0x1b8,  // ota_codec_config_
    0x1e5,  // ota_codec_peer_capability_
    0x212,  // ota_codec_peer_config_
    0x249,  // is_source_
    0x1f0,  // tAVDT_SCB::p_ccb on ColorOS 17
    false,
};

constexpr CodecLayout kMtkApi37Layout{
    StackProfile::kMtkApi37,
    20,     // AVDT_CODEC_SIZE on MTK Android 17
    0x1f8,  // sizeof(A2dpCodecConfigExt) on MTK Android 17
    0x60,   // current_config_
    false,
    0,      // MTK has no separate capability block at 0x78
    0xa0,   // local_capability_
    0xe0,   // selectable_capability_
    0x120,  // user_config_
    0x1a0,  // ota_codec_config_
    0x1b4,  // ota_codec_peer_capability_
    0x1c8,  // ota_codec_peer_config_
    0x1df,  // is_source_
    0x1a8,  // tAVDT_SCB::p_ccb on MTK Android 17
    true,
};

void set_stack_profile(StackProfile profile);
StackProfile stack_profile();
const CodecLayout& codec_layout();

// Maximum / default (ColorOS 17) codec info & allocation sizes.
constexpr size_t kCodecInfoSize = 45;
constexpr size_t kCodecObjectSize = 0x268;

}  // namespace port
