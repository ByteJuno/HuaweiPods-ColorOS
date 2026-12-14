// 作者：LostMyMind (Adapted for ColorOS 17)
#pragma once

#include <stdint.h>

namespace l2hc {

// ColorOS 17 PLK110 A2DP_CodecIndexStr reserves 16=AptX-Adaptive, 18=LHDCv3, 19=LHDCv5.
// Index 17 is free (UNKNOWN CODEC INDEX).
constexpr int32_t kIndex = 17;

bool init_codec(void* object);
bool set_peer_capability(void* object, const uint8_t* peer);
uint8_t select_codec(void* object, const uint8_t* peer, bool is_capability,
                     uint8_t* selected);
void set_rate_preference(uint32_t hz);
uint32_t preferred_rate();
uint32_t requested_rate_for(const void* object);
uint32_t last_rate_request_value();

}  // namespace l2hc
