#pragma once

#include <stddef.h>
#include <stdint.h>
#include <string.h>

#include "l2c_echo_protocol.h"

namespace l2hc {
namespace echo {

constexpr uint8_t kL2capCmdEchoReq = 0x08;
constexpr uint8_t kL2capCmdEchoRsp = 0x09;

// Pure, host-testable L2CAP signaling command inspector/splitter used by the MTK/AOSP
// process_l2cap_cmd hook. Walks `[code:1][id:1][len_lo:1][len_hi:1][payload:len]` frames in a
// signaling PDU:
//   - Any L2CAP Echo Req carrying Hiecho kReqMagic (0x3F) or Echo Rsp carrying Hiecho
//     kRspMagic (0xF3) / kReqMagic (0x3F) is delivered to `on_hiecho` and stripped from the
//     passthrough buffer (so stock L2CAP does not echo back raw 0x3F payloads).
//   - Every other signaling command (and non-Hiecho Echo pings) is copied verbatim into
//     `passthrough`.
// Returns the number of Hiecho commands extracted (0 means the caller should forward the original
// buffer directly without copying).
template <typename OnHiecho>
inline size_t split_l2cap_signaling_pdu(const uint8_t* pdu, uint16_t pkt_len,
                                        uint8_t* passthrough, size_t passthrough_cap,
                                        uint16_t* passthrough_len, OnHiecho&& on_hiecho) {
    if (passthrough_len) *passthrough_len = 0;
    if (!pdu || pkt_len < 4) return 0;

    // Fast pre-scan: avoid any copying on the 99.9% non-Hiecho L2CAP signaling path.
    bool has_hiecho = false;
    size_t pos = 0;
    while (pos + 4 <= pkt_len) {
        const uint8_t code = pdu[pos];
        const uint16_t cmd_len = static_cast<uint16_t>(pdu[pos + 2]) |
                                 (static_cast<uint16_t>(pdu[pos + 3]) << 8);
        if (pos + 4 + cmd_len > pkt_len) return 0;  // Malformed: let stock stack handle/reject it.
        const uint8_t* payload = pdu + pos + 4;
        if (cmd_len > 2 &&
            ((code == kL2capCmdEchoReq && payload[0] == kReqMagic) ||
             (code == kL2capCmdEchoRsp &&
              (payload[0] == kRspMagic || payload[0] == kReqMagic)))) {
            has_hiecho = true;
            break;
        }
        pos += 4 + cmd_len;
    }
    if (!has_hiecho) return 0;

    size_t extracted = 0;
    size_t out_pos = 0;
    pos = 0;
    while (pos + 4 <= pkt_len) {
        const uint8_t code = pdu[pos];
        const uint8_t id = pdu[pos + 1];
        const uint16_t cmd_len = static_cast<uint16_t>(pdu[pos + 2]) |
                                 (static_cast<uint16_t>(pdu[pos + 3]) << 8);
        const size_t total = 4 + static_cast<size_t>(cmd_len);
        if (pos + total > pkt_len) break;
        const uint8_t* payload = pdu + pos + 4;
        const bool is_hiecho =
            cmd_len > 2 &&
            ((code == kL2capCmdEchoReq && payload[0] == kReqMagic) ||
             (code == kL2capCmdEchoRsp &&
              (payload[0] == kRspMagic || payload[0] == kReqMagic)));
        if (is_hiecho) {
            on_hiecho(code, id, payload, cmd_len);
            ++extracted;
        } else if (passthrough && out_pos + total <= passthrough_cap) {
            memcpy(passthrough + out_pos, pdu + pos, total);
            out_pos += total;
        }
        pos += total;
    }
    if (passthrough_len) *passthrough_len = static_cast<uint16_t>(out_pos);
    return extracted;
}

}  // namespace echo
}  // namespace l2hc
