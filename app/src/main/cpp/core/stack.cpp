#include "port_api.h"

#include <android/log.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <link.h>
#include <pthread.h>
#include <stdint.h>
#include <string.h>
#include <unistd.h>

#include "codec_object.h"
#include "elf_symbols.h"
#include "registration.h"
#include "vendor_dispatch.h"

namespace port {
namespace {
using Hook = int (*)(void*, void*, void**);
using Unhook = int (*)(void*);
using Init = bool (*)(void*);
using Supports = bool (*)(int32_t);
using Construct = void (*)(void*, int32_t, bool);
using BaseConstruct = void (*)(void*, int32_t, uint64_t, const void*, int32_t);
using BaseDestroy = void (*)(void*);
using SizedDelete = void (*)(void*, size_t);
using IsSupported = bool (*)(void*, int32_t);
using CodecInfo = bool (*)(int32_t, void*, uint8_t*, void*);
using SetCodecConfig = uint8_t (*)(void*, const uint8_t*, bool, uint8_t*);
using SessionCall = void (*)();
using SetupCodec = bool (*)(const void*);
using SetupCodecAddr = bool (*)(const void*, uint64_t);

char g_image_path[512];
uintptr_t g_image_base;
int g_resolved_count;
bool g_stack_installed;
bool g_encoder_bound;
bool g_module_enabled = false;
bool g_l2hc_select_allowed = true;
pthread_mutex_t g_install_mutex = PTHREAD_MUTEX_INITIALIZER;

Hook hook;
Unhook unhook;
void* init_backup;
void* supports_backup;
void* construct_backup;
void* vendor_index_backup;
void* vendor_valid_backup;
void* vendor_init_backup;
void* vendor_encoder_backup;
void* generic_encoder_backup;
void* codec_info_qcom_backup;
void* codec_info_qcom_aidl_backup;
void* codec_info_aosp_backup;
void* codec_info_aosp_aidl_backup;
void* set_codec_config_backup;
void* start_req_backup;
void* scb_by_hdl_backup;
void* write_req_backup;
void* header_backup;
void* timestamp_backup;
BaseConstruct base_construct;
BaseDestroy base_destroy;
SizedDelete sized_delete;
IsSupported is_supported;

unsigned int supports_logs;
unsigned int factory_answer_logs;
unsigned int vendor_logs;
unsigned int start_fix_logs;
unsigned int write_req_logs;
unsigned long write_req_calls;
unsigned long write_req_ok;
unsigned long write_req_bad;
bool l2hc_encoder_active;

bool logs_left(unsigned int* counter) {
    return __atomic_fetch_add(counter, 1U, __ATOMIC_RELAXED) < 32U;
}

bool original_init(void* codecs) { return reinterpret_cast<Init>(init_backup)(codecs); }
bool original_supports(int32_t index) {
    bool result = reinterpret_cast<Supports>(supports_backup)(index);
    if (codec_for_index(index) && logs_left(&supports_logs)) info("provider_supports", result, index);
    return result;
}
void original_construct(void* object, int32_t index, bool source) {
    reinterpret_cast<Construct>(construct_backup)(object, index, source);
}
void construct_base(void* object, const CodecPlugin& codec) {
    // libc++ short string holding the codec name.
    struct ShortString { uint8_t bytes[24]; } name{};
    const size_t length = strnlen(codec.name, sizeof(name.bytes) - 2);
    name.bytes[0] = static_cast<uint8_t>(length * 2);
    memcpy(name.bytes + 1, codec.name, length);
    const int32_t idx = plugin_index(codec);
    memset(object, 0, codec_layout().object_size);
    base_construct(object, idx, codec.codec_id, &name, codec.priority);
    info("codec_constructed", idx, 0);
}
void destroy_base(void* object) { base_destroy(object); }
void free_object(void* object, size_t size) { sized_delete(object, size); }

constexpr bool kSessionRestartOn = true;

struct SessionTrioState {
    void* setup_backup;
    void* start_backup;
    void* end_backup;
    uint32_t configured_rate;
    uint32_t session_rate;
    bool session_started;
    bool session_registered;
    int id;
};

SessionTrioState g_qcom_session{{}, {}, {}, 0, 0, false, false, 1};
SessionTrioState g_aosp_session{{}, {}, {}, 0, 0, false, false, 2};
SessionTrioState g_mtk_aidl_session{{}, {}, {}, 0, 0, false, false, 12};
SessionTrioState g_mtk_aosp_session{{}, {}, {}, 0, 0, false, false, 11};
SessionTrioState g_mtk_vendor_session{{}, {}, {}, 0, 0, false, false, 13};

uint32_t encoder_rate;
bool encoder_rate_pending;
uint32_t g_preferred_rate;

void handle_start_session(SessionTrioState& s) {
    reinterpret_cast<SessionCall>(s.start_backup)();
    s.session_started = true;
    s.session_rate = s.configured_rate;
    s.session_registered = s.configured_rate != 0;
}

void handle_end_session(SessionTrioState& s) {
    reinterpret_cast<SessionCall>(s.end_backup)();
    s.session_started = false;
    s.session_rate = 0;
}

void after_setup_codec(SessionTrioState& s) {
    if (!is_module_enabled()) {
        encoder_rate_pending = false;
        s.configured_rate = 0;
        __atomic_store_n(&l2hc_encoder_active, false, __ATOMIC_RELAXED);
        return;
    }
    const bool new_registered_codec = encoder_rate_pending;
    s.configured_rate = encoder_rate_pending ? encoder_rate : 0;
    encoder_rate_pending = false;
    const bool registered = s.configured_rate != 0;
    if (!new_registered_codec) {
        __atomic_store_n(&l2hc_encoder_active, false, __ATOMIC_RELAXED);
    }
    if (s.session_started && registered != s.session_registered) {
        info("session_switch", s.session_registered, registered);
        handle_end_session(s);
        handle_start_session(s);
    } else if (kSessionRestartOn && s.configured_rate &&
               (new_registered_codec || (s.session_started && s.session_rate && s.session_rate != s.configured_rate))) {
        info("session_restart", s.id, static_cast<int>(s.configured_rate));
        if (s.session_started) handle_end_session(s);
        handle_start_session(s);
    }
}

bool handle_setup_codec(SessionTrioState& s, const void* config) {
    bool result = reinterpret_cast<SetupCodec>(s.setup_backup)(config);
    after_setup_codec(s);
    return result;
}

bool handle_setup_codec_addr(SessionTrioState& s, const void* config, uint64_t raw_addr) {
    bool result = reinterpret_cast<SetupCodecAddr>(s.setup_backup)(config, raw_addr);
    after_setup_codec(s);
    return result;
}

void observe_qcom_start() { handle_start_session(g_qcom_session); }
void observe_qcom_end() { handle_end_session(g_qcom_session); }
bool observe_qcom_setup(const void* c) { return handle_setup_codec(g_qcom_session, c); }

void observe_aosp_start() { handle_start_session(g_aosp_session); }
void observe_aosp_end() { handle_end_session(g_aosp_session); }
bool observe_aosp_setup(const void* c) { return handle_setup_codec(g_aosp_session, c); }

void observe_mtk_aidl_start() { handle_start_session(g_mtk_aidl_session); }
void observe_mtk_aidl_end() { handle_end_session(g_mtk_aidl_session); }
bool observe_mtk_aidl_setup(const void* c, uint64_t addr) {
    return handle_setup_codec_addr(g_mtk_aidl_session, c, addr);
}

void observe_mtk_aosp_start() { handle_start_session(g_mtk_aosp_session); }
void observe_mtk_aosp_end() { handle_end_session(g_mtk_aosp_session); }
bool observe_mtk_aosp_setup(const void* c, uint64_t addr) {
    return handle_setup_codec_addr(g_mtk_aosp_session, c, addr);
}

void observe_mtk_vendor_start() { handle_start_session(g_mtk_vendor_session); }
void observe_mtk_vendor_end() { handle_end_session(g_mtk_vendor_session); }
bool observe_mtk_vendor_setup(const void* c, uint64_t addr) {
    return handle_setup_codec_addr(g_mtk_vendor_session, c, addr);
}

int32_t system_index(const uint8_t* codec) {
    return reinterpret_cast<int32_t (*)(const uint8_t*)>(vendor_index_backup)(codec);
}
bool system_valid(const uint8_t* codec) {
    return reinterpret_cast<bool (*)(const uint8_t*)>(vendor_valid_backup)(codec);
}
bool system_init_capability(int32_t index, void* capability) {
    return reinterpret_cast<bool (*)(int32_t, void*)>(vendor_init_backup)(index, capability);
}
const EncoderInterface* system_encoder(const uint8_t* codec) {
    return reinterpret_cast<const EncoderInterface* (*)(const uint8_t*)>(vendor_encoder_backup)(codec);
}
bool system_header(const uint8_t* codec, BtHdr* packet, uint16_t frames) {
    return reinterpret_cast<bool (*)(const uint8_t*, BtHdr*, uint16_t)>(header_backup)(codec, packet, frames);
}
bool system_timestamp(const uint8_t* codec, const uint8_t* data, uint32_t* timestamp) {
    return reinterpret_cast<bool (*)(const uint8_t*, const uint8_t*, uint32_t*)>(timestamp_backup)(codec, data, timestamp);
}
VendorDispatch dispatch({system_index, system_valid, system_init_capability,
                         system_encoder, system_header, system_timestamp});

int32_t route_index(const uint8_t* codec) {
    if (!is_module_enabled()) return system_index(codec);
    int32_t result = dispatch.source_index(codec);
    if (codec_for_info(codec) && logs_left(&vendor_logs)) info("vendor_source_index", result, 0);
    return result;
}
bool route_valid(const uint8_t* codec) {
    if (!is_module_enabled()) return system_valid(codec);
    bool result = dispatch.source_valid(codec);
    if (codec_for_info(codec) && logs_left(&vendor_logs)) info("vendor_valid", result, codec[9]);
    return result;
}
bool route_init_capability(int32_t index, void* capability) {
    if (!is_module_enabled()) return system_init_capability(index, capability);
    bool result = dispatch.init_capability(index, capability);
    if (codec_for_index(index) && logs_left(&vendor_logs)) info("vendor_sep_capability", result, index);
    return result;
}
const EncoderInterface* route_encoder(const uint8_t* codec) {
    if (!is_module_enabled()) return system_encoder(codec);
    const EncoderInterface* result = dispatch.encoder(codec);
    if (codec_for_info(codec) && logs_left(&vendor_logs)) info("vendor_encoder_interface", result != nullptr, 0);
    return result;
}
const EncoderInterface* route_generic_encoder(const uint8_t* codec) {
    using GenericEncoder = const EncoderInterface* (*)(const uint8_t*);
    if (!is_module_enabled()) {
        __atomic_store_n(&l2hc_encoder_active, false, __ATOMIC_RELAXED);
        return reinterpret_cast<GenericEncoder>(generic_encoder_backup)(codec);
    }
    const CodecPlugin* plugin = codec_for_info(codec);
    __atomic_store_n(&l2hc_encoder_active, plugin != nullptr, __ATOMIC_RELAXED);
    if (plugin) {
        const EncoderInterface* result = plugin->encoder();
        if (logs_left(&vendor_logs)) info("generic_encoder", result != nullptr, plugin_index(*plugin));
        return result;
    }
    return reinterpret_cast<GenericEncoder>(generic_encoder_backup)(codec);
}

using StartReq = unsigned int (*)(uint8_t*, uint8_t);
using ScbByHdl = void* (*)(uint16_t);
unsigned int route_start_req(uint8_t* handles, uint8_t count) {
    auto original = reinterpret_cast<StartReq>(start_req_backup);
    unsigned int result = original(handles, count);
    if (!is_module_enabled() || result == 0 || !scb_by_hdl_backup ||
        !__atomic_load_n(&l2hc_encoder_active, __ATOMIC_RELAXED)) {
        return result;
    }
    if (logs_left(&start_fix_logs)) {
        info("start_req_fail", static_cast<int>(result),
             handles && count ? static_cast<int>(handles[0]) : -1);
    }
    const size_t ccb_off = codec_layout().scb_ccb_offset;
    auto scb = reinterpret_cast<ScbByHdl>(scb_by_hdl_backup);
    unsigned int active_handle = 0;
    for (unsigned int h = 1; h <= 96; ++h) {
        void* p = scb(static_cast<uint16_t>(h));
        if (!p) continue;
        // ColorOS 17: p_scb + 0x1f0; MediaTek Android 17: p_scb + 0x1a8.
        uintptr_t ccb = 0;
        memcpy(&ccb, static_cast<const uint8_t*>(p) + ccb_off, sizeof(ccb));
        if (!ccb) continue;
        if (active_handle != 0) {
            if (logs_left(&start_fix_logs))
                info("start_retry_ambiguous", static_cast<int>(active_handle), static_cast<int>(h));
            return result;
        }
        active_handle = h;
    }
    if (active_handle == 0) return result;
    uint8_t retry = static_cast<uint8_t>(active_handle);
    unsigned int again = original(&retry, 1);
    if (logs_left(&start_fix_logs)) info("start_retry", static_cast<int>(active_handle), static_cast<int>(again));
    if (again == 0) {
        if (handles && count) {
            handles[0] = retry;
            if (logs_left(&start_fix_logs))
                info("handle_writeback", static_cast<int>(retry), static_cast<int>(count));
        }
        return again;
    }
    return result;
}
bool route_header(const uint8_t* codec, BtHdr* packet, uint16_t frames) {
    if (!is_module_enabled()) return system_header(codec, packet, frames);
    return dispatch.build_header(codec, packet, frames);
}
bool route_timestamp(const uint8_t* codec, const uint8_t* data, uint32_t* timestamp) {
    if (!is_module_enabled()) return system_timestamp(codec, data, timestamp);
    return dispatch.packet_timestamp(codec, data, timestamp);
}

bool observe_init(void* codecs) {
    info("codec_init_begin", 0, 0);
    bool result = initialize_registration(codecs);
    info("codec_init_end", result, 0);
    if (result && is_module_enabled()) {
        for (size_t i = 0; i < codec_count(); ++i) {
            const CodecPlugin* plugin = codec_at(i);
            const int32_t idx = plugin_index(*plugin);
            info("codec_enabled", is_supported(codecs, idx), idx);
            if (plugin->on_stack_ready) plugin->on_stack_ready();
        }
    }
    return result;
}
bool observe_supports(int32_t index) {
    bool result = registration_supports(index);
    if (codec_for_index(index) && logs_left(&factory_answer_logs)) info("factory_answer", result, index);
    return result;
}
void observe_construct(void* object, int32_t index, bool source) {
    registration_construct(object, index, source);
}

bool has_suffix(const char* str, const char* suffix) {
    if (!str || !suffix) return false;
    size_t slen = strlen(str);
    size_t suflen = strlen(suffix);
    return slen >= suflen && strcmp(str + slen - suflen, suffix) == 0;
}

struct Image {
    bool found;
    uintptr_t base;
    char path[512];
};
int find_image(dl_phdr_info* entry, size_t, void* context) {
    if (!entry->dlpi_name || !has_suffix(entry->dlpi_name, "libbluetooth_jni.so")) return 0;
    auto* image = static_cast<Image*>(context);
    image->found = true;
    image->base = entry->dlpi_addr;
    size_t len = strlen(entry->dlpi_name);
    if (len < sizeof(image->path)) {
        memcpy(image->path, entry->dlpi_name, len + 1);
    }
    return 1;
}
bool target_process() {
    char cmdline[64]{};
    int fd = open("/proc/self/cmdline", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    ssize_t count = read(fd, cmdline, sizeof(cmdline) - 1);
    close(fd);
    return count > 0 && strcmp(cmdline, "com.android.bluetooth") == 0;
}

void install_session_trio(const char* image_path, uintptr_t base,
                          const char* setup_sym, const char* start_sym, const char* end_sym,
                          void* setup_fn, void* start_fn, void* end_fn,
                          SessionTrioState& state) {
    void* s = nullptr;
    void* st = nullptr;
    void* e = nullptr;
    SymbolQuery qs[] = {{setup_sym, &s}, {start_sym, &st}, {end_sym, &e}};
    if (resolve_symbols(image_path, base, qs, 3) != 3) return;
    if (hook(st, start_fn, &state.start_backup) != 0 || !state.start_backup) return;
    if (hook(e, end_fn, &state.end_backup) != 0 || !state.end_backup) {
        unhook(st);
        return;
    }
    if (hook(s, setup_fn, &state.setup_backup) != 0 || !state.setup_backup) {
        unhook(st);
        unhook(e);
        return;
    }
    info("session_restart_installed", 3, state.id);
}

void install_session_restart(const char* image_path, uintptr_t base) {
    if (!kSessionRestartOn) {
        info("session_restart_disabled", 0, 0);
        return;
    }
    // Primary on ColorOS 17 QTI: vendor::qcom::bluetooth::audio::a2dp
    install_session_trio(
        image_path, base,
        "_ZN6vendor4qcom9bluetooth5audio4a2dp11setup_codecERKN9bluetooth5audio4a2dp24ahal_codec_configurationE",
        "_ZN6vendor4qcom9bluetooth5audio4a2dp13start_sessionEv",
        "_ZN6vendor4qcom9bluetooth5audio4a2dp11end_sessionEv",
        reinterpret_cast<void*>(&observe_qcom_setup),
        reinterpret_cast<void*>(&observe_qcom_start),
        reinterpret_cast<void*>(&observe_qcom_end),
        g_qcom_session);
    // Fallback / AOSP generic path (1-arg setup_codec)
    install_session_trio(
        image_path, base,
        "_ZN9bluetooth5audio4a2dp11setup_codecERKNS1_24ahal_codec_configurationE",
        "_ZN9bluetooth5audio4a2dp13start_sessionEv",
        "_ZN9bluetooth5audio4a2dp11end_sessionEv",
        reinterpret_cast<void*>(&observe_aosp_setup),
        reinterpret_cast<void*>(&observe_aosp_start),
        reinterpret_cast<void*>(&observe_aosp_end),
        g_aosp_session);
    // MediaTek Android 17 (vivo X300 OriginOS 7): 2-arg setup_codec(..., RawAddress).
    // Hook AIDL trio first; fall back to generic/vendor MTK if AIDL trio is absent.
    if (stack_profile() == StackProfile::kMtkApi37) {
        install_session_trio(
            image_path, base,
            "_ZN9bluetooth5audio4aidl4a2dp11setup_codecERKNS0_4a2dp24ahal_codec_configurationE10RawAddress",
            "_ZN9bluetooth5audio4aidl4a2dp13start_sessionEv",
            "_ZN9bluetooth5audio4aidl4a2dp11end_sessionEv",
            reinterpret_cast<void*>(&observe_mtk_aidl_setup),
            reinterpret_cast<void*>(&observe_mtk_aidl_start),
            reinterpret_cast<void*>(&observe_mtk_aidl_end),
            g_mtk_aidl_session);
        if (!g_mtk_aidl_session.setup_backup) {
            install_session_trio(
                image_path, base,
                "_ZN9bluetooth5audio4a2dp11setup_codecERKNS1_24ahal_codec_configurationE10RawAddress",
                "_ZN9bluetooth5audio4a2dp13start_sessionEv",
                "_ZN9bluetooth5audio4a2dp11end_sessionEv",
                reinterpret_cast<void*>(&observe_mtk_aosp_setup),
                reinterpret_cast<void*>(&observe_mtk_aosp_start),
                reinterpret_cast<void*>(&observe_mtk_aosp_end),
                g_mtk_aosp_session);
        }
        if (!g_mtk_aidl_session.setup_backup && !g_mtk_aosp_session.setup_backup) {
            install_session_trio(
                image_path, base,
                "_ZN6vendor8mediatek9bluetooth5audio4a2dp11setup_codecERKN9bluetooth5audio4a2dp24ahal_codec_configurationE10RawAddress",
                "_ZN6vendor8mediatek9bluetooth5audio4a2dp13start_sessionEv",
                "_ZN6vendor8mediatek9bluetooth5audio4a2dp11end_sessionEv",
                reinterpret_cast<void*>(&observe_mtk_vendor_setup),
                reinterpret_cast<void*>(&observe_mtk_vendor_start),
                reinterpret_cast<void*>(&observe_mtk_vendor_end),
                g_mtk_vendor_session);
        }
    }
}

bool route_codec_info(int32_t index, void* codec_id, uint8_t* caps, void* cfg,
                      void* backup) {
    const auto original = reinterpret_cast<CodecInfo>(backup);
    const bool stock = original ? original(index, codec_id, caps, cfg) : false;
    if (!is_module_enabled()) return stock;
    const CodecPlugin* plugin = codec_for_index(index);
    if (!plugin) return stock;

    if (codec_id) {
        const uint64_t id = plugin->codec_id;
        memcpy(codec_id, &id, sizeof(id));
    }
    if (caps) {
        memset(caps, 0, codec_layout().codec_info_size);
        plugin->init_capability(caps);
    }
    if (cfg) {
        uint8_t* c = static_cast<uint8_t*>(cfg);
        const uint32_t rate = (g_preferred_rate >= 88200) ? 0x08 : 0x02;
        const uint32_t bits = 0x02, channels = 0x02;
        memcpy(c + 8, &rate, sizeof(rate));
        memcpy(c + 12, &bits, sizeof(bits));
        memcpy(c + 16, &channels, sizeof(channels));
    }
    if (logs_left(&vendor_logs)) {
        info("codec_info_route", index, (caps ? 1 : 0) | (cfg ? 2 : 0) | (codec_id ? 4 : 0));
    }
    return true;
}

bool route_codec_info_qcom(int32_t i, void* id, uint8_t* caps, void* cfg) {
    return route_codec_info(i, id, caps, cfg, codec_info_qcom_backup);
}
bool route_codec_info_qcom_aidl(int32_t i, void* id, uint8_t* caps, void* cfg) {
    return route_codec_info(i, id, caps, cfg, codec_info_qcom_aidl_backup);
}
bool route_codec_info_aosp(int32_t i, void* id, uint8_t* caps, void* cfg) {
    return route_codec_info(i, id, caps, cfg, codec_info_aosp_backup);
}
bool route_codec_info_aosp_aidl(int32_t i, void* id, uint8_t* caps, void* cfg) {
    return route_codec_info(i, id, caps, cfg, codec_info_aosp_aidl_backup);
}

uint8_t route_set_codec_config(void* self, const uint8_t* peer, bool is_cap, uint8_t* result) {
    const auto original = reinterpret_cast<SetCodecConfig>(set_codec_config_backup);
    const uint8_t status = original ? original(self, peer, is_cap, result) : 0xffU;
    if (!is_module_enabled()) return status;
    const CodecPlugin* plugin = peer ? codec_for_info(peer) : nullptr;
    if (!plugin || !plugin->make_config || !result) return status;
    uint8_t config[12] = {0};
    if (!plugin->make_config(self, peer, config)) return status;
    memcpy(result, config, sizeof(config));
    if (logs_left(&vendor_logs)) {
        info("set_config_result", static_cast<int>(is_cap), plugin_index(*plugin));
        info("set_config_bytes", config[7], config[8]);
    }
    return 0U;  // A2DP_SUCCESS (tA2DP_STATUS)
}

void install_set_config(const char* image_path, uintptr_t base) {
    static const char kSymbol[] = "_ZN18A2dpCodecConfigExt14setCodecConfigEPKhbPh";
    void* target = nullptr;
    SymbolQuery query[] = {{kSymbol, &target}};
    resolve_symbols(image_path, base, query, 1);
    if (!target) {
        info("set_config_symbol_missing", 0, 0);
        return;
    }
    if (hook(target, reinterpret_cast<void*>(&route_set_codec_config),
             &set_codec_config_backup) == 0 &&
        set_codec_config_backup) {
        info("set_config_installed", 1, 0);
    } else {
        info("set_config_hook_failed", 0, 0);
    }
}

void install_codec_info(const char* image_path, uintptr_t base) {
    struct Layer {
        const char* symbol;
        CodecInfo replacement;
        void** backup;
        int id;
    };
    const Layer layers[] = {
        {"_ZN6vendor4qcom9bluetooth5audio4a2dp8provider10codec_infoE23btav_a2dp_codec_index_tPN9bluetooth4a2dp7CodecIdEPhP24btav_a2dp_codec_config_t",
         &route_codec_info_qcom, &codec_info_qcom_backup, 1},
        {"_ZN6vendor4qcom9bluetooth5audio4aidl4a2dp8provider10codec_infoE23btav_a2dp_codec_index_tPN9bluetooth4a2dp7CodecIdEPhP24btav_a2dp_codec_config_t",
         &route_codec_info_qcom_aidl, &codec_info_qcom_aidl_backup, 2},
        {"_ZN9bluetooth5audio4a2dp8provider10codec_infoE23btav_a2dp_codec_index_tPNS_4a2dp7CodecIdEPhP24btav_a2dp_codec_config_t",
         &route_codec_info_aosp, &codec_info_aosp_backup, 3},
        {"_ZN9bluetooth5audio4aidl4a2dp8provider10codec_infoE23btav_a2dp_codec_index_tPNS_4a2dp7CodecIdEPhP24btav_a2dp_codec_config_t",
         &route_codec_info_aosp_aidl, &codec_info_aosp_aidl_backup, 4},
    };
    int installed = 0;
    for (const Layer& layer : layers) {
        void* target = nullptr;
        SymbolQuery query[] = {{layer.symbol, &target}};
        if (resolve_symbols(image_path, base, query, 1) != 1 || !target) continue;
        if (hook(target, reinterpret_cast<void*>(layer.replacement), layer.backup) == 0 &&
            *layer.backup) {
            ++installed;
            info("codec_info_layer", layer.id, 0);
        } else if (*layer.backup) {
            unhook(target);
        }
    }
    info("codec_info_installed", installed, 0);
}

void install_generic_encoder(const char* image_path, uintptr_t base) {
    void* target = nullptr;
    SymbolQuery query[] = {{"_Z24A2DP_GetEncoderInterfacePKh", &target}};
    if (resolve_symbols(image_path, base, query, 1) != 1) {
        info("generic_encoder_unavailable", 0, 0);
        return;
    }
    if (hook(target, reinterpret_cast<void*>(&route_generic_encoder),
             &generic_encoder_backup) != 0 ||
        !generic_encoder_backup) {
        if (generic_encoder_backup) unhook(target);
        info("generic_encoder_hook_failed", 0, 0);
        return;
    }
    info("generic_encoder_installed", 1, 0);
}

void install_start_req(const char* image_path, uintptr_t base) {
    void* target = nullptr;
    void* scb = nullptr;
    SymbolQuery queries[] = {
        {"_Z13AVDT_StartReqPhh", &target},
        {"_Z15avdt_scb_by_hdlh", &scb},
    };
    if (resolve_symbols(image_path, base, queries, 2) != 2) {
        info("start_req_unavailable", 0, 0);
        return;
    }
    scb_by_hdl_backup = scb;
    if (hook(target, reinterpret_cast<void*>(&route_start_req), &start_req_backup) != 0 ||
        !start_req_backup) {
        if (start_req_backup) unhook(target);
        info("start_req_hook_failed", 0, 0);
        return;
    }
    info("start_req_installed", 1, 0);
}

using WriteReqOpt = unsigned int (*)(uint8_t, void*, uint32_t, uint8_t, uint8_t);
unsigned int route_write_req(uint8_t handle, void* packet, uint32_t timestamp,
                             uint8_t num, uint8_t opt) {
    auto original = reinterpret_cast<WriteReqOpt>(write_req_backup);
    unsigned int result = original(handle, packet, timestamp, num, opt);
    if (result == 0) {
        __atomic_fetch_add(&write_req_ok, 1UL, __ATOMIC_RELAXED);
    } else {
        const unsigned long bad = __atomic_fetch_add(&write_req_bad, 1UL, __ATOMIC_RELAXED) + 1;
        if (logs_left(&write_req_logs) || bad <= 4 || bad % 64 == 0) {
            info("write_req_err", static_cast<int>(handle), static_cast<int>(result));
        }
    }
    const unsigned long total = __atomic_fetch_add(&write_req_calls, 1UL, __ATOMIC_RELAXED) + 1;
    if (total <= 4 && result == 0) {
        info("write_req", static_cast<int>(handle), static_cast<int>(result));
    }
    return result;
}

void install_write_req(const char* image_path, uintptr_t base) {
    void* target = nullptr;
    SymbolQuery queries[] = {{"_Z16AVDT_WriteReqOpthP6BT_HDRjhh", &target}};
    if (resolve_symbols(image_path, base, queries, 1) != 1) {
        info("write_req_unavailable", 0, 0);
        return;
    }
    if (hook(target, reinterpret_cast<void*>(&route_write_req), &write_req_backup) != 0 ||
        !write_req_backup) {
        if (write_req_backup) unhook(target);
        info("write_req_hook_failed", 0, 0);
        return;
    }
    info("write_req_installed", 1, 0);
}

void detect_stack_profile(const char* image_path, uintptr_t base) {
    // Use MediaTek-unique sentinels (note: OPLUS also defines setHdtStatus, so do NOT use
    // setHdtStatus alone here; setLdacAbrBlacklist and vendor::mediatek::... are MTK-exclusive).
    void* mtk_ldac_abr = nullptr;
    void* mtk_setup = nullptr;
    SymbolQuery queries[] = {
        {"_ZN15A2dpCodecConfig19setLdacAbrBlacklistEh", &mtk_ldac_abr},
        {"_ZN6vendor8mediatek9bluetooth5audio4a2dp11setup_codecERKN9bluetooth5audio4a2dp24ahal_codec_configurationE10RawAddress",
         &mtk_setup},
    };
    resolve_symbols(image_path, base, queries, 2);
    const bool mtk = (mtk_ldac_abr != nullptr) || (mtk_setup != nullptr);
    set_stack_profile(mtk ? StackProfile::kMtkApi37 : StackProfile::kColorOs17);
    info("stack_profile", mtk ? 1 : 0, static_cast<int>(codec_layout().object_size));
}

size_t bind_codecs(const StackApi& stack) {
    const CodecPlugin* const* list = nullptr;
    size_t count = 0;
    port_codecs(&list, &count);
    const CodecPlugin* usable[kMaxCodecs];
    size_t kept = 0;
    for (size_t i = 0; i < count && kept < kMaxCodecs; ++i) {
        const bool bound = list[i]->bind(stack);
        info("codec_bound", bound, plugin_index(*list[i]));
        if (bound) usable[kept++] = list[i];
    }
    set_codecs(usable, kept);
    g_encoder_bound = kept > 0;
    return kept;
}

struct ScopedUnlock {
    pthread_mutex_t* mutex;
    ~ScopedUnlock() { pthread_mutex_unlock(mutex); }
};

void install() {
    pthread_mutex_lock(&g_install_mutex);
    ScopedUnlock unlock{&g_install_mutex};
    static bool attempted;
    if (attempted || !hook || !unhook || !is_module_enabled()) return;
    Image image{};
    dl_iterate_phdr(find_image, &image);
    if (!image.found || image.path[0] == '\0') return;
    attempted = true;
    memcpy(g_image_path, image.path, sizeof(g_image_path));
    g_image_base = image.base;

    void* init_target = nullptr;
    void* supports_target = nullptr;
    void* construct_target = nullptr;
    void* vendor_index_target = nullptr;
    void* vendor_valid_target = nullptr;
    void* vendor_init_target = nullptr;
    void* vendor_encoder_target = nullptr;
    void* header_target = nullptr;
    void* timestamp_target = nullptr;
    void* base_construct_target = nullptr;
    void* base_destroy_target = nullptr;
    void* sized_delete_target = nullptr;
    void* is_supported_target = nullptr;
    void* allocate_target = nullptr;

    // ColorOS 17 PLK110 A2dpCodecs::init calls vendor::qcom::...::supports_codec;
    // fall back to AOSP bluetooth::audio::a2dp::provider::supports_codec if QCOM symbol absent.
    const char* supports_sym_qcom =
        "_ZN6vendor4qcom9bluetooth5audio4a2dp8provider14supports_codecE23btav_a2dp_codec_index_t";
    const char* supports_sym_aosp =
        "_ZN9bluetooth5audio4a2dp8provider14supports_codecE23btav_a2dp_codec_index_t";
    {
        SymbolQuery probe[] = {{supports_sym_qcom, &supports_target}};
        if (resolve_symbols(image.path, image.base, probe, 1) != 1) {
            supports_sym_qcom = supports_sym_aosp;
        }
        supports_target = nullptr;
    }

    SymbolQuery queries[] = {
        {"_ZN10A2dpCodecs4initEv", &init_target},
        {supports_sym_qcom, &supports_target},
        {"_ZN18A2dpCodecConfigExtC1E23btav_a2dp_codec_index_tb", &construct_target},
        {"_Z27A2DP_VendorSourceCodecIndexPKh", &vendor_index_target},
        {"_Z29A2DP_IsVendorSourceCodecValidPKh", &vendor_valid_target},
        {"_Z26A2DP_VendorInitCodecConfig23btav_a2dp_codec_index_tP14AvdtpSepConfig",
         &vendor_init_target},
        {"_Z30A2DP_VendorGetEncoderInterfacePKh", &vendor_encoder_target},
        {"_Z21A2DP_BuildCodecHeaderPKhP6BT_HDRt", &header_target},
        {"_Z23A2DP_GetPacketTimestampPKhS0_Pj", &timestamp_target},
        {"_ZN15A2dpCodecConfigC2E23btav_a2dp_codec_index_tN9bluetooth4a2dp7CodecIdERKNSt3__1"
         "12basic_stringIcNS4_11char_traitsIcEENS4_9allocatorIcEEEE26btav_a2dp_codec_priority_t",
         &base_construct_target},
        {"_ZN15A2dpCodecConfigD2Ev", &base_destroy_target},
        {"_ZdlPvm", &sized_delete_target},
        {"_ZN10A2dpCodecs16isSupportedCodecE23btav_a2dp_codec_index_t", &is_supported_target},
        {"_Z10osi_mallocm", &allocate_target},
    };
    constexpr size_t kQueries = sizeof(queries) / sizeof(queries[0]);
    size_t resolved = resolve_symbols(image.path, image.base, queries, kQueries);
    g_resolved_count = static_cast<int>(resolved);
    for (size_t i = 0; i < kQueries; ++i)
        if (!*queries[i].address) info("symbol_missing", static_cast<int>(i), 0);
    if (resolved != kQueries) return;
    detect_stack_profile(g_image_path, image.base);
    if (bind_codecs({reinterpret_cast<Allocate>(allocate_target), g_image_path, image.base}) == 0) {
        info("no_codecs", 0, 0);
        return;
    }
    base_construct = reinterpret_cast<BaseConstruct>(base_construct_target);
    base_destroy = reinterpret_cast<BaseDestroy>(base_destroy_target);
    sized_delete = reinterpret_cast<SizedDelete>(sized_delete_target);
    is_supported = reinterpret_cast<IsSupported>(is_supported_target);
    bind_registration({{original_init, original_supports, original_construct, construct_base},
                       destroy_base, free_object});
    void* targets[] = {supports_target,      construct_target,      vendor_index_target,
                       vendor_valid_target,  vendor_init_target,    vendor_encoder_target,
                       header_target,        timestamp_target,      init_target};
    void* replacements[] = {reinterpret_cast<void*>(&observe_supports),
                            reinterpret_cast<void*>(&observe_construct),
                            reinterpret_cast<void*>(&route_index),
                            reinterpret_cast<void*>(&route_valid),
                            reinterpret_cast<void*>(&route_init_capability),
                            reinterpret_cast<void*>(&route_encoder),
                            reinterpret_cast<void*>(&route_header),
                            reinterpret_cast<void*>(&route_timestamp),
                            reinterpret_cast<void*>(&observe_init)};
    void** backups[] = {&supports_backup, &construct_backup, &vendor_index_backup,
                        &vendor_valid_backup, &vendor_init_backup, &vendor_encoder_backup,
                        &header_backup, &timestamp_backup, &init_backup};
    for (int i = 0; i < 9; ++i) {
        int result = hook(targets[i], replacements[i], backups[i]);
        if (result != 0 || !*backups[i]) {
            if (result == 0) unhook(targets[i]);
            for (int j = i - 1; j >= 0; --j) unhook(targets[j]);
            info("hook_failed", i, 0);
            return;
        }
    }
    g_stack_installed = true;
    info("installed", 9, static_cast<int>(codec_count()));
    install_set_config(g_image_path, image.base);
    install_codec_info(g_image_path, image.base);
    install_session_restart(g_image_path, image.base);
    install_generic_encoder(g_image_path, image.base);
    install_start_req(g_image_path, image.base);
    install_write_req(g_image_path, image.base);
}

void library_loaded(const char* name, void*) {
    if (is_module_enabled() && has_suffix(name, "libbluetooth_jni.so")) install();
}
}  // namespace

void info(const char* event, int a, int b) {
    __android_log_print(ANDROID_LOG_WARN, "HuaweiPods-L2HC", "stage=module event=%s pid=%d a=%d b=%d",
                        event, getpid(), a, b);
}

int add_hook(void* target, void* replacement, void** backup) {
    return hook ? hook(target, replacement, backup) : -1;
}

int remove_hook(void* target) {
    return unhook ? unhook(target) : -1;
}

void note_encoder_rate(uint32_t rate) {
    encoder_rate = rate;
    encoder_rate_pending = true;
}

void note_preferred_rate(uint32_t rate) {
    g_preferred_rate = rate;
}

uint32_t preferred_rate() {
    return g_preferred_rate;
}

uint32_t write_req_fail_count() {
    return static_cast<uint32_t>(__atomic_load_n(&write_req_bad, __ATOMIC_RELAXED));
}

void set_module_enabled(bool enabled) {
    __atomic_store_n(&g_module_enabled, enabled, __ATOMIC_RELAXED);
}

bool is_module_enabled() {
    return __atomic_load_n(&g_module_enabled, __ATOMIC_RELAXED);
}

void set_l2hc_select_allowed(bool allowed) {
    __atomic_store_n(&g_l2hc_select_allowed, allowed, __ATOMIC_RELAXED);
}

bool l2hc_select_allowed() {
    return __atomic_load_n(&g_l2hc_select_allowed, __ATOMIC_RELAXED);
}

void try_install() { install(); }

bool is_stack_installed() { return __atomic_load_n(&g_stack_installed, __ATOMIC_RELAXED); }
int resolved_symbol_count() { return __atomic_load_n(&g_resolved_count, __ATOMIC_RELAXED); }
bool is_encoder_bound() { return __atomic_load_n(&g_encoder_bound, __ATOMIC_RELAXED); }
bool is_mtk_stack() { return stack_profile() == StackProfile::kMtkApi37; }

}  // namespace port

using NativeOnModuleLoaded = void (*)(const char*, void*);
struct NativeAPIEntries {
    uint32_t version;
    port::Hook hook_func;
    port::Unhook unhook_func;
};
extern "C" __attribute__((visibility("default"), used))
NativeOnModuleLoaded native_init(const NativeAPIEntries* api) {
    if (!port::target_process() || !api) return nullptr;
    port::hook = api->hook_func;
    port::unhook = api->unhook_func;
    return port::library_loaded;
}
