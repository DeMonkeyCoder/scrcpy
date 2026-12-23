#ifndef SC_MICROPHONE_ENCODER_H
#define SC_MICROPHONE_ENCODER_H

#include "common.h"

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <libavcodec/avcodec.h>

// At low bit rates, the overhead of the network headers is more than the size
// of the encoded audio, so use rather long frames (40ms)
#define SC_MICROPHONE_ENCODER_FRAME_SAMPLES 1920

#define SC_MICROPHONE_ENCODER_MAX_PACKET_SIZE 2048

// Encode the microphone audio (48kHz, mono, 16-bit) to OPUS
struct sc_microphone_encoder {
    AVCodecContext *ctx;
    AVFrame *frame;
    AVPacket *packet;
};

bool
sc_microphone_encoder_init(struct sc_microphone_encoder *encoder,
                           uint32_t bit_rate);

void
sc_microphone_encoder_destroy(struct sc_microphone_encoder *encoder);

/**
 * Encode SC_MICROPHONE_ENCODER_FRAME_SAMPLES samples to a single packet
 *
 * The buffer must be able to contain SC_MICROPHONE_ENCODER_MAX_PACKET_SIZE
 * bytes.
 *
 * Return the packet size, or 0 on error.
 */
size_t
sc_microphone_encoder_encode(struct sc_microphone_encoder *encoder,
                             const int16_t *samples, uint8_t *buf);

#endif
