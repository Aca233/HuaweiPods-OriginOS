// 作者：极昼D (Adapted for HuaweiPods-ColorOS)
#include "hvs_hid_hook.h"

#include <atomic>
#include <cmath>
#include <time.h>
#include <stdio.h>
#include <stdint.h>
#include <string.h>

#include "elf_symbols.h"
#include "hvs_stage.h"
#include "port_api.h"

namespace l2hc {
namespace hvs_hid {
namespace {

using HhCoData = void (*)(uint8_t, uint8_t*, uint16_t);
using RejectIncomingConnection = void (*)(uint8_t);
using HhOpenHandler = void (*)(void* conn);

struct HhConnectStatus {
    uint32_t value;
    uint32_t pad[7];
};
using BtifHhConnect = HhConnectStatus (*)(const void* link_spec, bool direct);

constexpr char kSymHhCoData[] = "_Z14bta_hh_co_datahPht";
constexpr char kSymRejectIncoming[] = "_ZL26reject_incoming_connectionh";
constexpr char kSymHhOpenHandler[] = "_ZL15hh_open_handlerR12tBTA_HH_CONN";
constexpr char kSymBtifHhConnect[] = "_Z15btif_hh_connectRK11AclLinkSpecb";
constexpr char kSymCancelPending[] =
    "_ZL40cancel_pending_incoming_connection_timerb";

constexpr uint64_t kNoTargetAddr = ~uint64_t{0};
constexpr int kMaxMemRanges = 512;
constexpr int kMaxBssRefs = 24;

struct MemRange {
    uintptr_t start;
    uintptr_t end;
    bool readable;
    bool writable;
};

std::atomic<bool> g_installed{false};
std::atomic<bool> g_root_installed{false};
std::atomic<uint32_t> g_frames{0};
std::atomic<uint32_t> g_seen_259{0};
std::atomic<bool> g_parse_failed_logged{false};
std::atomic<int64_t> g_last_frame_ns{0};
std::atomic<bool> g_order_bad{false};
std::atomic<bool> g_order_abnormal_pending{false};
std::atomic<uint64_t> g_target_addr{kNoTargetAddr};
std::atomic<bool> g_resuming{false};
HhCoData original_co_data = nullptr;
RejectIncomingConnection original_reject_incoming = nullptr;
HhOpenHandler original_hh_open_handler = nullptr;
BtifHhConnect btif_hh_connect_fn = nullptr;
uint8_t* g_pending_incoming = nullptr;

int load_mem_ranges(MemRange* ranges, int max_ranges) {
    FILE* maps = fopen("/proc/self/maps", "re");
    if (!maps) return 0;
    int count = 0;
    char line[512];
    while (fgets(line, sizeof(line), maps)) {
        unsigned long start = 0;
        unsigned long end = 0;
        char perms[8] = {0};
        if (sscanf(line, "%lx-%lx %7s", &start, &end, perms) != 3) continue;
        if (count >= max_ranges) break;
        ranges[count].start = static_cast<uintptr_t>(start);
        ranges[count].end = static_cast<uintptr_t>(end);
        ranges[count].readable = perms[0] == 'r';
        ranges[count].writable = perms[1] == 'w';
        ++count;
    }
    fclose(maps);
    return count;
}

bool range_covers(const MemRange* ranges, int count, uintptr_t addr,
                  size_t len, bool need_write) {
    if (addr + len < addr) return false;
    for (int i = 0; i < count; ++i) {
        const MemRange& r = ranges[i];
        if (!r.readable || (need_write && !r.writable)) continue;
        if (addr >= r.start && addr + len <= r.end) return true;
    }
    return false;
}

uintptr_t readable_limit(const MemRange* ranges, int count, uintptr_t addr) {
    for (int i = 0; i < count; ++i) {
        const MemRange& r = ranges[i];
        if (r.readable && addr >= r.start && addr < r.end) return r.end;
    }
    return 0;
}

bool contains_ref(const uintptr_t* refs, int count, uintptr_t addr) {
    for (int i = 0; i < count; ++i) {
        if (refs[i] == addr) return true;
    }
    return false;
}

int collect_writable_refs(uintptr_t func, size_t scan_len,
                          const MemRange* ranges, int range_count,
                          uintptr_t* out, int max_out) {
    if (!func) return 0;
    const uintptr_t map_end = readable_limit(ranges, range_count, func);
    if (!map_end) return 0;
    uintptr_t end = func + scan_len;
    if (end > map_end) end = map_end;
    int count = 0;
    for (uintptr_t pc = func; pc + 8 <= end; pc += 4) {
        const uint32_t insn = *reinterpret_cast<const uint32_t*>(pc);
        // ADRP Xd, label
        if ((insn & 0x9F000000u) != 0x90000000u) continue;
        const int rd = static_cast<int>(insn & 0x1Fu);
        const uint64_t immlo = (insn >> 29) & 0x3u;
        const uint64_t immhi = (insn >> 5) & 0x7FFFFu;
        const int64_t imm =
            (static_cast<int64_t>(((immhi << 2) | immlo) << 43)) >> 43;
        const uintptr_t page =
            (pc & ~static_cast<uintptr_t>(0xFFF)) +
            static_cast<uintptr_t>(imm << 12);
        for (int step = 1; step <= 2; ++step) {
            const uintptr_t pc2 = pc + static_cast<uintptr_t>(step) * 4;
            if (pc2 + 4 > end) break;
            const uint32_t insn2 = *reinterpret_cast<const uint32_t*>(pc2);
            // ADD (immediate), 64-bit: sf=1, op=0, S=0
            if ((insn2 & 0xFF800000u) != 0x91000000u) continue;
            const int rn2 = static_cast<int>((insn2 >> 5) & 0x1Fu);
            if (rn2 != rd) continue;
            const uint64_t imm12 = (insn2 >> 10) & 0xFFFu;
            const bool shift12 = ((insn2 >> 22) & 1u) != 0;
            const uintptr_t target =
                page + static_cast<uintptr_t>(imm12 << (shift12 ? 12 : 0));
            if (!range_covers(ranges, range_count, target, 0x18, true)) {
                continue;
            }
            if (!contains_ref(out, count, target) && count < max_out) {
                out[count++] = target;
            }
        }
    }
    return count;
}

// 交叉验证 cancel/reject/hh_open_handler/btif_hh_connect 共同引用的可写静态变量。
// ColorOS 17 实测:
//   cancel_pending_incoming_connection_timer size=0x138
//   reject_incoming_connection               size=0x260
//   hh_open_handler                          size=0x810 (pending_incoming ref at +0x714)
//   btif_hh_connect                          size=0x8d8 (pending_incoming ref at +0x664)
uint8_t* resolve_pending_incoming(const port::StackApi& stack, void* hh_open,
                                  void* btif_connect, void* reject_incoming,
                                  void* cancel_pending) {
    if (!hh_open || !btif_connect || !reject_incoming || !cancel_pending) {
        return nullptr;
    }
    MemRange ranges[kMaxMemRanges];
    const int range_count = load_mem_ranges(ranges, kMaxMemRanges);
    if (!range_count) return nullptr;

    uintptr_t cancel_refs[kMaxBssRefs];
    uintptr_t reject_refs[kMaxBssRefs];
    uintptr_t open_refs[kMaxBssRefs];
    uintptr_t connect_refs[kMaxBssRefs];
    const int nc = collect_writable_refs(
        reinterpret_cast<uintptr_t>(cancel_pending), 0x200, ranges, range_count,
        cancel_refs, kMaxBssRefs);
    const int nr = collect_writable_refs(
        reinterpret_cast<uintptr_t>(reject_incoming), 0x340, ranges, range_count,
        reject_refs, kMaxBssRefs);
    const int no = collect_writable_refs(
        reinterpret_cast<uintptr_t>(hh_open), 0x900, ranges, range_count,
        open_refs, kMaxBssRefs);
    const int nb = collect_writable_refs(
        reinterpret_cast<uintptr_t>(btif_connect), 0xa00, ranges, range_count,
        connect_refs, kMaxBssRefs);
    port::info("hvs_hid_pending_scan", nc * 1000 + nr, no * 1000 + nb);

    uintptr_t candidates[8];
    int candidate_count = 0;
    for (int i = 0; i < nc && candidate_count < 8; ++i) {
        const uintptr_t addr = cancel_refs[i];
        if (contains_ref(reject_refs, nr, addr) &&
            contains_ref(open_refs, no, addr) &&
            contains_ref(connect_refs, nb, addr)) {
            if (!contains_ref(candidates, candidate_count, addr)) {
                candidates[candidate_count++] = addr;
            }
        }
    }
    if (candidate_count > 1) {
        uintptr_t aligned = 0;
        int aligned_count = 0;
        for (int i = 0; i < candidate_count; ++i) {
            if ((candidates[i] & 7u) == 0) {
                aligned = candidates[i];
                ++aligned_count;
            }
        }
        if (aligned_count == 1) {
            candidate_count = 1;
            candidates[0] = aligned;
        }
    }
    if (candidate_count != 1) {
        port::info("hvs_hid_pending_ambiguous", candidate_count, nc * 100 + nr);
        return nullptr;
    }
    uint8_t* result = reinterpret_cast<uint8_t*>(candidates[0]);
    port::info("hvs_hid_pending_resolved",
               static_cast<int>((candidates[0] - stack.base) & 0x7fffffff), 1);
    return result;
}

uint64_t pack_addr(const uint8_t* addr) {
    uint64_t value = 0;
    for (int i = 0; i < 6; ++i) {
        value |= static_cast<uint64_t>(addr[i]) << (8 * i);
    }
    return value;
}

bool pending_matches_target(const uint8_t* pending, uint64_t target,
                            const uint8_t* conn) {
    if (!pending || !conn) return false;
    if (pack_addr(pending + 1) != target) return false;
    if (pending[7] != conn[7] || pending[8] != conn[8] ||
        pending[9] != conn[9]) {
        return false;
    }
    return true;
}

bool parse_hid_imu(const uint8_t* data, uint16_t len, int32_t* order_out,
                   float q_out[4]) {
    if (!data || len < 8 || data[0] != 0x2B || data[1] != 0x59) return false;
    bool have_order = false;
    bool have_q = false;
    int32_t order = 0;
    float q[4] = {1.0f, 0.0f, 0.0f, 0.0f};
    size_t pos = 2;
    while (pos + 2 <= len) {
        const uint8_t type = data[pos];
        const uint8_t tlv_len = data[pos + 1];
        const size_t value_at = pos + 2;
        if (value_at + tlv_len > len) break;
        if (type == 1 && tlv_len >= 4) {
            memcpy(&order, data + value_at, sizeof(order));
            have_order = true;
        } else if (type == 2 && tlv_len >= 16) {
            memcpy(q, data + value_at, sizeof(q));
            have_q = true;
        }
        pos = value_at + tlv_len;
    }
    if (!have_order || !have_q) return false;
    const float norm = q[0]*q[0] + q[1]*q[1] + q[2]*q[2] + q[3]*q[3];
    if (!std::isfinite(norm) || norm < 0.25f || norm > 4.0f) return false;
    *order_out = order;
    memcpy(q_out, q, sizeof(q));
    return true;
}

void hook_bta_hh_co_data(uint8_t handle, uint8_t* data, uint16_t len) {
    if (port::is_module_enabled() && data && len >= 8 && data[0] == 0x2B && data[1] == 0x59) {
        const uint32_t seen =
            g_seen_259.fetch_add(1, std::memory_order_relaxed) + 1;
        if (seen <= 3) {
            port::info("hvs_hid_seen", static_cast<int>(seen), hvs::enabled() ? 1 : 0);
        }
        if (hvs::enabled()) {
            int32_t order = 0;
            float q[4];
            if (parse_hid_imu(data, len, &order, q)) {
                if (order == -1) {
                    if (!g_order_bad.exchange(true)) {
                        g_order_abnormal_pending.store(true, std::memory_order_release);
                        port::info("hvs_hid_order_abnormal", order, static_cast<int>(seen));
                    }
                } else {
                    if (g_order_bad.exchange(false)) {
                        g_order_abnormal_pending.store(false, std::memory_order_release);
                        port::info("hvs_hid_order_recovered", order, static_cast<int>(seen));
                    }
                    if (order < 0) { if (original_co_data) original_co_data(handle, data, len); return; }
                    timespec now{};
                    clock_gettime(CLOCK_MONOTONIC, &now);
                    g_last_frame_ns.store(static_cast<int64_t>(now.tv_sec)*1000000000LL + now.tv_nsec);
                    hvs::set_quaternion(q[0], q[2], -q[3], -q[1]);
                    const uint32_t n =
                        g_frames.fetch_add(1, std::memory_order_relaxed) + 1;
                    if (n <= 3 || (n % 360) == 0) {
                        port::info("hvs_hid_imu", static_cast<int>(n), order);
                    }
                }
            } else if (!g_parse_failed_logged.exchange(true)) {
                port::info("hvs_hid_parse_failed", len, 0);
            }
        }
    }
    if (original_co_data) original_co_data(handle, data, len);
}

void hook_hh_open_handler(void* conn) {
    if (original_hh_open_handler) original_hh_open_handler(conn);
    if (!port::is_module_enabled()) return;
    if (!conn || !g_pending_incoming || !btif_hh_connect_fn) return;
    const uint64_t target = g_target_addr.load(std::memory_order_acquire);
    if (target == kNoTargetAddr) return;
    const uint8_t* c = static_cast<const uint8_t*>(conn);
    if (!pending_matches_target(g_pending_incoming, target, c)) return;
    if (g_resuming.exchange(true)) return;
    port::info("hvs_hid_resume_incoming", static_cast<int>(c[9]), 0);
    HhConnectStatus status = btif_hh_connect_fn(g_pending_incoming, true);
    port::info("hvs_hid_resume_result", static_cast<int>(status.value),
               static_cast<int>(c[9]));
    g_resuming.store(false);
}

void hook_reject_incoming_connection(uint8_t handle) {
    if (port::is_module_enabled()) {
        const uint64_t target = g_target_addr.load(std::memory_order_acquire);
        if (g_pending_incoming && target != kNoTargetAddr &&
            pack_addr(g_pending_incoming + 1) == target &&
            g_pending_incoming[9] == handle) {
            port::info("hvs_hid_keep_target_pending", static_cast<int>(handle), 1);
            return;
        }
    }
    if (original_reject_incoming) original_reject_incoming(handle);
}

}  // namespace

void set_target_addr(const uint8_t addr[6]) {
    if (!addr) {
        g_target_addr.store(kNoTargetAddr, std::memory_order_release);
        return;
    }
    const uint64_t packed = pack_addr(addr);
    g_target_addr.store(packed == 0 ? kNoTargetAddr : packed,
                        std::memory_order_release);
}

bool install(const port::StackApi& stack) {
    if (g_installed.load()) return true;
    void* co_data = nullptr;
    void* reject_incoming = nullptr;
    void* hh_open = nullptr;
    void* btif_connect = nullptr;
    void* cancel_pending = nullptr;
    port::SymbolQuery queries[] = {
        {kSymHhCoData, &co_data},
        {kSymRejectIncoming, &reject_incoming},
        {kSymHhOpenHandler, &hh_open},
        {kSymBtifHhConnect, &btif_connect},
        {kSymCancelPending, &cancel_pending},
    };
    const size_t found =
        port::resolve_symbols(stack.image, stack.base, queries, 5);
    port::info("hvs_hid_symbols", static_cast<int>(found), 5);
    if (!co_data) {
        port::info("hvs_hid_symbol_missing", 0, 0);
        return false;
    }
    void* backup = nullptr;
    if (port::add_hook(co_data, reinterpret_cast<void*>(&hook_bta_hh_co_data),
                       &backup) != 0 ||
        !backup) {
        port::info("hvs_hid_hook_failed", 0, 0);
        return false;
    }
    original_co_data = reinterpret_cast<HhCoData>(backup);

    if (reject_incoming) {
        void* reject_backup = nullptr;
        if (port::add_hook(reject_incoming,
                           reinterpret_cast<void*>(
                               &hook_reject_incoming_connection),
                           &reject_backup) == 0 &&
            reject_backup) {
            original_reject_incoming =
                reinterpret_cast<RejectIncomingConnection>(reject_backup);
            port::info("hvs_hid_reject_installed", 0, 0);
        } else {
            port::info("hvs_hid_reject_hook_failed", 0, 0);
        }
    } else {
        port::info("hvs_hid_reject_symbol_missing", 0, 0);
    }

    if (hh_open && btif_connect) {
        g_pending_incoming = resolve_pending_incoming(
            stack, hh_open, btif_connect, reject_incoming, cancel_pending);
        if (g_pending_incoming) {
            void* open_backup = nullptr;
            if (port::add_hook(hh_open,
                               reinterpret_cast<void*>(&hook_hh_open_handler),
                               &open_backup) == 0 &&
                open_backup) {
                original_hh_open_handler =
                    reinterpret_cast<HhOpenHandler>(open_backup);
                btif_hh_connect_fn =
                    reinterpret_cast<BtifHhConnect>(btif_connect);
                g_root_installed.store(true, std::memory_order_release);
                port::info("hvs_hid_root_installed", 1, 0);
            } else {
                port::info("hvs_hid_root_hook_failed", 0, 0);
                g_pending_incoming = nullptr;
            }
        } else {
            port::info("hvs_hid_root_resolve_failed",
                       cancel_pending ? 1 : 0, 0);
        }
    } else {
        port::info("hvs_hid_root_symbol_missing", hh_open ? 1 : 0,
                   btif_connect ? 1 : 0);
    }

    g_installed.store(true);
    port::info("hvs_hid_installed", 0, 0);
    return true;
}

bool is_root_installed() {
    return g_root_installed.load(std::memory_order_acquire);
}

uint32_t frame_count() { return g_frames.load(std::memory_order_acquire); }
int64_t ms_since_last_frame() {
    const int64_t last = g_last_frame_ns.load(std::memory_order_acquire);
    if (last <= 0) return -1;
    timespec now{}; clock_gettime(CLOCK_MONOTONIC, &now);
    return (static_cast<int64_t>(now.tv_sec)*1000000000LL + now.tv_nsec - last)/1000000LL;
}

bool take_order_abnormal() {
    return g_order_abnormal_pending.exchange(false, std::memory_order_acq_rel);
}

}  // namespace hvs_hid
}  // namespace l2hc
