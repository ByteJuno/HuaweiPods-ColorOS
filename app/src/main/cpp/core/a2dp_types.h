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

// Verified on PLK110 A2dpCodecs::init (0x268 bytes allocation for A2dpCodecConfigExt).
constexpr size_t kCodecInfoSize = 45;
constexpr size_t kCodecObjectSize = 0x268;

}  // namespace port
