#pragma once

// Verified field offsets of ColorOS 17 (PLK110) A2dpCodecConfig / A2dpCodecConfigExt objects.

#include <stddef.h>
#include <stdint.h>
#include <string.h>

#include "a2dp_types.h"

namespace port::codec_object {

// Default (ColorOS 17) btav_a2dp_codec_config_t block offsets.
constexpr size_t kCurrent = 0x38;
constexpr size_t kCapability = 0x78;
constexpr size_t kLocal = 0xb8;
constexpr size_t kSelectable = 0xf8;
constexpr size_t kUser = 0x138;
// Codec information elements (codec_layout().codec_info_size each).
constexpr size_t kOta = 0x1b8;
constexpr size_t kPeerCapability = 0x1e5;
constexpr size_t kPeerConfig = 0x212;
// Boolean flag is_source_ inside A2dpCodecConfigExt.
constexpr size_t kIsSource = 0x249;

// Runtime active-stack offsets (ColorOS 17 QTI vs vivo OriginOS 7 MTK Android 17).
inline size_t off_current() { return codec_layout().current; }
inline bool has_capability_block() { return codec_layout().has_capability; }
inline size_t off_capability() { return codec_layout().capability; }
inline size_t off_local() { return codec_layout().local; }
inline size_t off_selectable() { return codec_layout().selectable; }
inline size_t off_user() { return codec_layout().user; }
inline size_t off_ota() { return codec_layout().ota; }
inline size_t off_peer_capability() { return codec_layout().peer_capability; }
inline size_t off_peer_config() { return codec_layout().peer_config; }
inline size_t off_is_source() { return codec_layout().is_source; }

// BluetoothCodecConfig sample-rate bits (AOSP SAMPLE_RATE_*).
constexpr uint32_t kRate44100 = 0x01;
constexpr uint32_t kRate48k = 0x02;
constexpr uint32_t kRate88200 = 0x04;
constexpr uint32_t kRate96k = 0x08;
constexpr uint32_t kBits16 = 0x01;
constexpr uint32_t kBits24 = 0x02;
constexpr uint32_t kStereo = 0x02;

// A2DP status codes returned by the codec table's select.
constexpr uint8_t kSuccess = 0x00;
constexpr uint8_t kBadCodec = 0x29;
constexpr uint8_t kUnsupported = 0xc3;

inline uint8_t* field(void* object, size_t offset) {
    return static_cast<uint8_t*>(object) + offset;
}
inline const uint8_t* field(const void* object, size_t offset) {
    return static_cast<const uint8_t*>(object) + offset;
}

inline uint32_t get_u32(const void* object, size_t offset) {
    uint32_t value;
    memcpy(&value, field(object, offset), sizeof(value));
    return value;
}

inline void set_u32(void* object, size_t offset, uint32_t value) {
    memcpy(field(object, offset), &value, sizeof(value));
}

inline void set_audio(void* object, size_t offset, int32_t index, uint32_t rates, uint32_t bits,
                      uint32_t channels) {
    set_u32(object, offset, static_cast<uint32_t>(index));
    set_u32(object, offset + 8, rates);
    set_u32(object, offset + 12, bits);
    set_u32(object, offset + 16, channels);
}

inline void set_info(uint8_t* target, const uint8_t* source, size_t size) {
    const size_t limit = codec_layout().codec_info_size;
    memset(target, 0, limit);
    memcpy(target, source, size < limit ? size : limit);
}

}  // namespace port::codec_object
