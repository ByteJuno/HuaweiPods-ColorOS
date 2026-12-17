// 作者：LostMyMind (Adapted for ColorOS 17 OPLUS Echo)
#include "l2c_echo_hook.h"

#include <atomic>
#include <string.h>
#include <time.h>

#include "elf_symbols.h"
#include "l2c_echo_protocol.h"
#include "l2c_echo_rsp.h"
#include "l2c_echo_state.h"
#include "l2c_sdp_forge.h"
#include "port_api.h"

namespace l2hc {
namespace echo {
namespace {

// ColorOS 17 unified L2CAP echo entry:
// bool oplus_l2c_main_handle_echo_command(tL2C_LCB* lcb, uint8_t cmd_code, uint8_t id, uint8_t* data, uint16_t len)
using OplusEchoCmdCb = bool (*)(void*, uint8_t, uint8_t, uint8_t*, uint16_t);
// void l2cu_send_peer_echo_rsp(tL2C_LCB* lcb, uint8_t id, uint8_t* data, uint16_t len)
using SendPeerRsp = void (*)(void*, uint8_t, uint8_t*, uint16_t);
// void* l2cu_build_header(tL2C_LCB* lcb, uint16_t len, uint8_t cmd, uint8_t signal_id)
using BuildHeader = void* (*)(void*, uint16_t, uint8_t, uint8_t);
// void l2c_link_check_send_pkts(tL2C_LCB* lcb, uint16_t local_cid, void* p_buf)
using LinkCheckSendPkts = void (*)(void*, uint16_t, void*);
// tL2C_LCB* l2cu_find_lcb_by_bd_addr(const RawAddress& addr, tBT_TRANSPORT transport)
using FindLcbByBd = void* (*)(const void*, int);
// void bta_av_conn_cback(uint8_t handle, const RawAddress& addr, uint8_t event, tAVDT_CTRL* ctrl, uint8_t scb_index)
using AvdtConnCb = void (*)(uint8_t, const void*, uint8_t, void*, uint8_t);

constexpr char kSymOplusEchoCmd[] = "_Z34oplus_l2c_main_handle_echo_commandP8tL2C_LCBhhPht";
constexpr char kSymSendRsp[] = "_Z23l2cu_send_peer_echo_rspP8tL2C_LCBhPht";
constexpr char kSymBuildHdr[] = "_Z17l2cu_build_headerP8tL2C_LCBthh";
constexpr char kSymSendPkts[] = "_Z24l2c_link_check_send_pktsP8tL2C_LCBtP6BT_HDR";
constexpr char kSymFindLcb[] = "_Z24l2cu_find_lcb_by_bd_addrRK10RawAddress13tBT_TRANSPORT";
constexpr char kSymConnCb[] = "_Z17bta_av_conn_cbackhRK10RawAddresshP10tAVDT_CTRLh";

constexpr uint8_t kL2capCmdEchoReq = 0x08;
constexpr uint8_t kL2capCmdEchoRsp = 0x09;
constexpr size_t kLcbBdAddrOffset = 0x38;   // Verified in oplus_L2CA_recv_peer_echo_req
constexpr size_t kL2cPayloadOffset = 0x14;  // Verified in l2cu_send_peer_echo_rsp / l2cu_build_header
constexpr uint16_t kMaxEchoPayload = 512;

std::atomic<bool> g_enabled{false};
std::atomic<bool> g_installed{false};
std::atomic<uint8_t> g_next_sig_id{1};

OplusEchoCmdCb original_oplus_echo_cmd = nullptr;
SendPeerRsp send_peer_rsp = nullptr;
BuildHeader build_header = nullptr;
LinkCheckSendPkts link_check_send_pkts = nullptr;
FindLcbByBd find_lcb_by_bd = nullptr;
AvdtConnCb original_conn_cb = nullptr;

State state;

uint32_t now_ms() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint32_t>(ts.tv_sec * 1000 + ts.tv_nsec / 1000000);
}

uint8_t s_response[512];
uint8_t s_request[64];
uint8_t s_proactive[64];
uint8_t s_out[64];
uint8_t s_payload[512];

unsigned int s_cap_logs;
unsigned int s_sid_logs;
unsigned int s_echo_logs;
unsigned int s_at_logs;

constexpr uint8_t kDescMode = 1;
constexpr unsigned kMaxCapAsks = 2;
constexpr uint8_t kAvdtConnectEvt = 0x10;
constexpr uint8_t kAvdtDisconnectEvt = 0x11;

uint8_t alloc_signal_id() {
    uint8_t cur = g_next_sig_id.fetch_add(1, std::memory_order_relaxed);
    return cur == 0 ? 1 : cur;
}

bool send_request_lcb(void* lcb, const uint8_t* frame, int len) {
    if (!lcb || !build_header || !link_check_send_pkts || !frame || len <= 0 ||
        len > static_cast<int>(kMaxEchoPayload)) {
        return false;
    }
    const uint8_t sig_id = alloc_signal_id();
    void* p_buf = build_header(lcb, static_cast<uint16_t>(len), kL2capCmdEchoReq, sig_id);
    if (!p_buf) {
        port::info("echo_build_hdr_null", len, sig_id);
        return false;
    }
    memcpy(static_cast<uint8_t*>(p_buf) + kL2cPayloadOffset, frame, static_cast<size_t>(len));
    link_check_send_pkts(lcb, 0, p_buf);
    state.note_tx(frame, static_cast<size_t>(len));
    port::info("echo_req_sent", len, frame[1]);
    return true;
}

bool send_request(const uint8_t* bd, const uint8_t* frame, int len) {
    if (!find_lcb_by_bd || !bd || len <= 0) return false;
    void* lcb = find_lcb_by_bd(bd, 1);  // tBT_TRANSPORT_BR_EDR = 1
    if (!lcb) {
        static unsigned int missing_logs;
        if ((missing_logs++ & 0x3ff) == 0) port::info("echo_lcb_missing", 0, 0);
        return false;
    }
    return send_request_lcb(lcb, frame, len);
}

void cap_send(Link* lk, uint8_t* buf, size_t cap) {
    if (!lk || !buf) return;
    const int len = build_cap_request(buf, cap);
    if (len <= 0) return;
    if (!send_request(lk->bd, buf, len)) return;
    ++lk->cap_asks;
    port::info("echo_cap_sent", len, static_cast<int>(lk->cap_asks));
}

void adv_send(Link* lk) {
    if (!lk) return;
    uint8_t value[39];
    memset(value, 0, sizeof(value));
    value[0] = 2;
    const int len = build_msgid_frame(kSvcPairConn, kCmdSevAdv, kMsgSevAdv,
                                      value, sizeof(value), s_out, sizeof(s_out));
    if (len > 0) send_request(lk->bd, s_out, len);
}

void acct_send(Link* lk) {
    if (!lk) return;
    uint8_t value[33];
    memset(value, 0, sizeof(value));
    value[0] = 4;
    const int len = build_msgid_frame(kSvcPairConn, kCmdAcctHash, kMsgAcctHash,
                                      value, sizeof(value), s_out, sizeof(s_out));
    if (len > 0) send_request(lk->bd, s_out, len);
}

void desc_send(Link* lk) {
    if (!lk || lk->sent_desc) return;
    const int len = build_desc_request(s_out, sizeof(s_out), kDescMode);
    if (len <= 0) return;
    if (!send_request(lk->bd, s_out, len)) return;
    lk->sent_desc = true;
    port::info("echo_desc_sent", len, kMsgDeviceDesc);
    adv_send(lk);
    acct_send(lk);
}

void desc_tick(Link* lk) {
    if (!lk || lk->sent_desc) return;
    if (lk->sid_n == 0) return;
    if (!lk->cap_acked) return;
    bool has9 = false;
    for (uint8_t i = 0; i < lk->sid_n; ++i) {
        if (lk->sids[i] == 9) { has9 = true; break; }
    }
    if (!has9) {
        lk->sent_desc = true;
        port::info("echo_desc_skipped", lk->sid_n, 0);
        return;
    }
    desc_send(lk);
}

void audio_cap_req_send(Link* lk) {
    if (!lk || lk->sent_caps) return;
    lk->sent_caps = true;
    uint8_t caps[kAudioCapLen];
    memcpy(caps, lk->has_caps ? lk->caps : kAudioCapDefault, sizeof(caps));
    const int len = build_audio_cap_request(s_out, sizeof(s_out), caps);
    if (len > 0) {
        send_request(lk->bd, s_out, len);
        port::info("echo_audiocap_sent", len, lk->has_caps ? 1 : 0);
    }
}

void note_peer_sids(Link* lk, const uint8_t* value, size_t vl) {
    const bool has9 = note_sids(lk, value, vl);
    if (!value || vl == 0 || vl > 10) return;
    port::info("echo_peer_sids", static_cast<int>(vl), has9 ? 1 : 0);
}

bool handle_hiecho_frame(void* lcb, uint8_t cmd_code, uint8_t id, uint8_t* data, uint16_t len) {
    const uint8_t* bd = static_cast<const uint8_t*>(lcb) + kLcbBdAddrOffset;

    if (data[0] == kReqMagic && state.is_own_echo(data, len)) {
        port::info("echo_own_dropped", id, len);
        return true;
    }

    if (cmd_code == kL2capCmdEchoRsp || data[0] == kRspMagic) {
        if (data[0] != kRspMagic) return false;
        if (state.rsp_total() < 40)
            port::info("echo_rx_rsp", (data[1] << 8) | data[2], len);
        state.note_rsp();
        Link* lk = state.link(bd, true, now_ms());

        if (lk && data[1] == kSvcServiceCap && data[2] == kCmdServiceCap) {
            const size_t plen = static_cast<size_t>(len) - 5;
            if (plen >= 3) {
                uint8_t sids[10];
                const int n = decode_sid_list(data + 3, plen, sids, sizeof(sids));
                if (n > 0) note_peer_sids(lk, sids, static_cast<size_t>(n));
            }
            lk->cap_acked = true;
            port::info("echo_cap_acked", static_cast<int>(len), 1);
        }

        Echo1 peer{};
        if (decode_peer_echo1(data, len, &peer) == 0) {
            if (lk) {
                lk->got_sdp = true;
                lk->negotiated = true;
                lk->peer = peer;
                state.note_negotiated(lk);
            }
            port::info("echo_negotiated_rsp", id, peer.product);
        }
        desc_tick(lk);
        return true;
    }

    if (cmd_code == kL2capCmdEchoReq && data[0] == kReqMagic) {
        if (state.req_total() < 40)
            port::info("echo_rx_req", (data[0] << 8) | data[1], (data[2] << 8) | (len & 0xFF));
        Link* lk = state.link(bd, true, now_ms());
        if (lk) {
            lk->seen = true;
            ++lk->req;
            if (lk->req == 1) sdp_forge_trigger();
        }
        state.note_req();

        if (len > 5) {
            const size_t plen = static_cast<size_t>(len) - 5;
            RspRule rule = kRuleNone;
            const int blen = build_rsp(&state, lk, data[1], data[2], data + 3,
                                       plen, s_payload, sizeof(s_payload), &rule);
            if (blen > 0 && send_peer_rsp) {
                const int rlen = build_response(data, s_payload,
                                                static_cast<size_t>(blen),
                                                s_response, sizeof(s_response));
                if (rlen > 0) {
                    const uint8_t rsp_id = id != 0 ? id : alloc_signal_id();
                    send_peer_rsp(lcb, rsp_id, s_response, static_cast<uint16_t>(rlen));
                    state.note_tx(s_response, static_cast<size_t>(rlen));
                    if (rule == kRuleEcho1 && s_echo_logs < 8) {
                        ++s_echo_logs;
                        port::info("echo_sdp_answered", id, rlen);
                    }
                    if (rule == kRuleSid && s_sid_logs < 8) {
                        ++s_sid_logs;
                        port::info("echo_sid_rsp", rlen, static_cast<int>(len));
                    }
                    if (rule == kRuleAudioCap && s_cap_logs < 8) {
                        ++s_cap_logs;
                        port::info("echo_audio_cap_rsp", s_payload[3], s_payload[7]);
                    }
                    if (rule == kRuleAt && s_at_logs < 8) {
                        ++s_at_logs;
                        port::info("echo_at_rsp", static_cast<int>(data[2]), rlen);
                    }
                }
            }
        }

        if (lk && !lk->cap_acked && lk->cap_asks < kMaxCapAsks &&
            data[1] == kSvcServiceCap && data[2] == kCmdServiceCap) {
            cap_send(lk, s_out, sizeof(s_out));
        }

        if (lk && lk->negotiated) audio_cap_req_send(lk);

        if (lk && lk->seen && !lk->negotiated && !lk->sent_sdp) {
            int qlen = build_echo1_request(s_request, sizeof(s_request), kDefaultEcho1);
            if (qlen > 0) {
                lk->sent_sdp = true;
                send_request_lcb(lcb, s_request, qlen);
            }
        }
        desc_tick(lk);
        return true;
    }

    return false;
}

bool hook_oplus_echo_cmd(void* lcb, uint8_t cmd_code, uint8_t id, uint8_t* data, uint16_t len) {
    if (g_enabled.load(std::memory_order_relaxed) && port::is_module_enabled() &&
        lcb && data && len > 2 && (data[0] == kReqMagic || data[0] == kRspMagic)) {
        if (handle_hiecho_frame(lcb, cmd_code, id, data, len)) {
            return true;
        }
    }
    return original_oplus_echo_cmd
               ? original_oplus_echo_cmd(lcb, cmd_code, id, data, len)
               : false;
}

void hook_conn_cb(uint8_t handle, const void* addr, uint8_t event, void* ctrl,
                  uint8_t scb_index) {
    if (g_enabled.load(std::memory_order_relaxed) && port::is_module_enabled() && addr &&
        (event == kAvdtConnectEvt || event == kAvdtDisconnectEvt)) {
        const uint8_t* bd = static_cast<const uint8_t*>(addr);
        if ((bd[0] | bd[1] | bd[2] | bd[3] | bd[4] | bd[5]) != 0) {
            if (event == kAvdtDisconnectEvt) {
                state.reset_handshake(bd);
                port::info("echo_reset_on_disconnect", scb_index, event);
            } else {
                state.reset_handshake(bd);
                port::info("echo_reset_on_connect", scb_index, event);
                sdp_forge_trigger();
                Link* lk = state.link(bd, true, now_ms());
                if (lk && !lk->sent_sdp && !lk->negotiated) {
                    int qlen = build_echo1_request(s_proactive, sizeof(s_proactive), kDefaultEcho1);
                    if (qlen > 0 && send_request(bd, s_proactive, qlen)) {
                        lk->sent_sdp = true;
                        port::info("echo_proactive", event, qlen);
                    }
                }
                if (lk && !lk->cap_acked && lk->cap_asks < kMaxCapAsks) {
                    cap_send(lk, s_proactive, sizeof(s_proactive));
                }
            }
        }
    }
    if (original_conn_cb) original_conn_cb(handle, addr, event, ctrl, scb_index);
}

}  // namespace

bool install(const port::StackApi& stack) {
    if (g_installed.load()) return true;
    void* echo_cmd_target = nullptr;
    void* send_rsp_target = nullptr;
    void* build_hdr_target = nullptr;
    void* send_pkts_target = nullptr;
    void* find_lcb_target = nullptr;
    void* conn_cb_target = nullptr;
    port::SymbolQuery queries[] = {
        {kSymOplusEchoCmd, &echo_cmd_target},
        {kSymSendRsp, &send_rsp_target},
        {kSymBuildHdr, &build_hdr_target},
        {kSymSendPkts, &send_pkts_target},
        {kSymFindLcb, &find_lcb_target},
        {kSymConnCb, &conn_cb_target},
    };
    constexpr size_t kQueryCount = sizeof(queries) / sizeof(queries[0]);
    size_t found = port::resolve_symbols(stack.image, stack.base, queries, kQueryCount);
    port::info("echo_symbols", static_cast<int>(found), static_cast<int>(kQueryCount));

    if (echo_cmd_target && send_rsp_target && build_hdr_target && send_pkts_target && find_lcb_target) {
        send_peer_rsp = reinterpret_cast<SendPeerRsp>(send_rsp_target);
        build_header = reinterpret_cast<BuildHeader>(build_hdr_target);
        link_check_send_pkts = reinterpret_cast<LinkCheckSendPkts>(send_pkts_target);
        find_lcb_by_bd = reinterpret_cast<FindLcbByBd>(find_lcb_target);

        void* backup = nullptr;
        if (port::add_hook(echo_cmd_target, reinterpret_cast<void*>(&hook_oplus_echo_cmd),
                           &backup) == 0 && backup) {
            original_oplus_echo_cmd = reinterpret_cast<OplusEchoCmdCb>(backup);
            port::info("echo_oplus_hook_installed", 1, 0);
        } else {
            port::info("echo_hook_failed", 0, 0);
        }
    }

    if (conn_cb_target && build_header && link_check_send_pkts && find_lcb_by_bd) {
        void* conn_backup = nullptr;
        if (port::add_hook(conn_cb_target, reinterpret_cast<void*>(&hook_conn_cb),
                           &conn_backup) == 0 && conn_backup) {
            original_conn_cb = reinterpret_cast<AvdtConnCb>(conn_backup);
            port::info("echo_conn_installed", 0, 0);
        } else {
            port::info("echo_conn_hook_failed", 0, 0);
        }
    }

    sdp_forge_install(stack);

    g_installed.store(true, std::memory_order_release);
    port::info("echo_installed", 1, 0);
    return original_oplus_echo_cmd != nullptr;
}

void start_sdp_forge() {
    if (!g_installed.load(std::memory_order_acquire)) return;
    if (!g_enabled.load(std::memory_order_relaxed) || !port::is_module_enabled()) return;
    sdp_forge_start_early();
}

void set_enabled(bool enabled) {
    g_enabled.store(enabled, std::memory_order_relaxed);
}

bool is_enabled() { return g_enabled.load(std::memory_order_relaxed); }

}  // namespace echo
}  // namespace l2hc
