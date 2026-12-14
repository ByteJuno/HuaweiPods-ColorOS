// 作者：LostMyMind (Adapted for ColorOS 17 12-slot CodecTable)
#include "l2hc_codec_table.h"

#include "l2hc_codec_state.h"
#include "l2hc_interface.h"
#include "port_api.h"

namespace l2hc {
namespace {

int32_t bitrate(const void*) {
    return static_cast<int32_t>(current_bitrate_bps());
}
bool no_marker(const void*) { return false; }
bool no_offload_extension(const void*) { return false; }
void noop_abr_blacklist(void*, uint8_t) {}
void noop_hdt_status(void*, bool) {}
void noop_lossless_status(void*, bool) {}
void debug(void*, int32_t) {}

}  // namespace

port::CodecTable make_codec_table(void (*destroy)(void*),
                                  void (*delete_object)(void*)) {
    return {destroy,
            delete_object,
            bitrate,
            no_marker,
            no_offload_extension,
            noop_abr_blacklist,
            noop_hdt_status,
            noop_lossless_status,
            select_codec,
            set_peer_capability,
            init_codec,
            debug};
}

}  // namespace l2hc
