#include "codec_plugin.h"

namespace port {
namespace {
const CodecPlugin* codecs[kMaxCodecs];
size_t count;
int32_t active_profile = static_cast<int32_t>(StackProfile::kColorOs17);
}  // namespace

void set_stack_profile(StackProfile profile) {
    __atomic_store_n(&active_profile, static_cast<int32_t>(profile), __ATOMIC_RELEASE);
}

StackProfile stack_profile() {
    return static_cast<StackProfile>(__atomic_load_n(&active_profile, __ATOMIC_ACQUIRE));
}

const CodecLayout& codec_layout() {
    return stack_profile() == StackProfile::kMtkApi37 ? kMtkApi37Layout : kColorOs17Layout;
}

void set_codecs(const CodecPlugin* const* list, size_t size) {
    count = 0;
    for (size_t i = 0; i < size && count < kMaxCodecs; ++i) {
        if (list[i]) codecs[count++] = list[i];
    }
}

size_t codec_count() { return count; }

const CodecPlugin* codec_at(size_t position) { return position < count ? codecs[position] : nullptr; }

int codec_position(int32_t index) {
    for (size_t i = 0; i < count; ++i) {
        if (plugin_index(*codecs[i]) == index) return static_cast<int>(i);
    }
    return -1;
}

const CodecPlugin* codec_for_index(int32_t index) {
    int position = codec_position(index);
    return position < 0 ? nullptr : codecs[position];
}

const CodecPlugin* codec_for_info(const uint8_t* codec_info) {
    if (!codec_info) return nullptr;
    for (size_t i = 0; i < count; ++i) {
        if (codecs[i]->matches(codec_info)) return codecs[i];
    }
    return nullptr;
}

}  // namespace port
