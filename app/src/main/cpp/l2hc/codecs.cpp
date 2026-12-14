#include "l2hc_codec.h"
#include "port_api.h"

void port_codecs(const port::CodecPlugin* const** codecs, size_t* count) {
    static const port::CodecPlugin* const kCodecs[] = {
        l2hc::plugin(),
    };
    *codecs = kCodecs;
    *count = sizeof(kCodecs) / sizeof(kCodecs[0]);
}
