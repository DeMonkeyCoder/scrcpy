#ifndef SC_MICROPHONE_H
#define SC_MICROPHONE_H

#include "common.h"

#include <stdbool.h>
#include <SDL3/SDL_audio.h>

#include "microphone_encoder.h"
#include "util/net.h"
#include "util/thread.h"

// Capture the computer microphone, and send it to the device
struct sc_microphone {
    sc_socket socket;
    SDL_AudioStream *stream;

    bool encode;
    struct sc_microphone_encoder encoder; // only initialized if encode is true

    sc_thread thread;
    sc_mutex mutex;
    sc_cond cond;
    bool data_available;
    bool stopped;

    const struct sc_microphone_callbacks *cbs;
    void *cbs_userdata;
};

struct sc_microphone_callbacks {
    void (*on_ended)(struct sc_microphone *mic, bool error, void *userdata);
};

/**
 * If bit_rate is 0, then the audio is sent uncompressed
 */
bool
sc_microphone_init(struct sc_microphone *mic, sc_socket socket,
                   uint32_t bit_rate,
                   const struct sc_microphone_callbacks *cbs,
                   void *cbs_userdata);

void
sc_microphone_destroy(struct sc_microphone *mic);

bool
sc_microphone_start(struct sc_microphone *mic);

void
sc_microphone_stop(struct sc_microphone *mic);

void
sc_microphone_join(struct sc_microphone *mic);

#endif
