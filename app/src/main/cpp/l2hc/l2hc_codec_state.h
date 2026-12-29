// 作者：LostMyMind (Adapted for ColorOS 17)
#pragma once

#include <stdint.h>

#include "a2dp_types.h"

namespace l2hc {

// ColorOS 17 PLK110 reserves 16=AptX-Adaptive, 18=LHDCv3, 19=LHDCv5 -> index 17 is free.
// MediaTek Android 17 (vivo X300 OriginOS 7) places idx > 8 in ordered_sink_codecs_ -> index 5 (LC3).
constexpr int32_t kIndex = 17;
constexpr int32_t kIndexMtk = 5;

inline int32_t active_index() {
    return port::stack_profile() == port::StackProfile::kMtkApi37 ? kIndexMtk : kIndex;
}

bool init_codec(void* object);
bool set_peer_capability(void* object, const uint8_t* peer);
uint8_t select_codec(void* object, const uint8_t* peer, bool is_capability,
                     uint8_t* selected);
void set_rate_preference(uint32_t hz);
uint32_t preferred_rate();
uint32_t requested_rate_for(const void* object);
uint32_t last_rate_request_value();

}  // namespace l2hc
