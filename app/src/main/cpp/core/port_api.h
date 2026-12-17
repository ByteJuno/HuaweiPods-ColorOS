#pragma once

#include <stddef.h>
#include <stdint.h>

#include "codec_plugin.h"

namespace port {

// Module log line (tag HuaweiPods-L2HC).
void info(const char* event, int a, int b);

void note_encoder_rate(uint32_t rate);
void note_preferred_rate(uint32_t rate);
uint32_t preferred_rate();
uint32_t write_req_fail_count();

void set_module_enabled(bool enabled);
bool is_module_enabled();
void try_install();
bool is_stack_installed();
int resolved_symbol_count();
bool is_encoder_bound();

using HookFn = int (*)(void*, void*, void**);
using UnhookFn = int (*)(void*);
int add_hook(void* target, void* replacement, void** backup);
int remove_hook(void* target);

}  // namespace port

void port_codecs(const port::CodecPlugin* const** codecs, size_t* count);
