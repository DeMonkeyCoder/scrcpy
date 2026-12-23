#include "common.h"

#include <assert.h>
#include <stdint.h>
#include <stdlib.h>
#include <libavcodec/avcodec.h>

#include "microphone_encoder.h"

static void fill(int16_t *samples, unsigned index) {
    // Alternate between a triangle wave and silence
    bool silence = index % 20 >= 10;
    for (unsigned i = 0; i < SC_MICROPHONE_ENCODER_FRAME_SAMPLES; ++i) {
        int phase = i % 96;
        int value = phase < 48 ? phase : 96 - phase;
        samples[i] = silence ? 0 : (value - 24) * 300;
    }
}

static void test_constant_packet_size(void) {
    // Skip the test if FFmpeg is built without libopus
    if (!avcodec_find_encoder_by_name("libopus")) {
        exit(77);
    }

    struct sc_microphone_encoder encoder;
    bool ok = sc_microphone_encoder_init(&encoder, 24000);
    assert(ok);

    int16_t samples[SC_MICROPHONE_ENCODER_FRAME_SAMPLES];
    uint8_t packet[SC_MICROPHONE_ENCODER_MAX_PACKET_SIZE];

    // The server relies on the fact that all packets have the same size
    for (unsigned i = 0; i < 50; ++i) {
        fill(samples, i);
        size_t size = sc_microphone_encoder_encode(&encoder, samples, packet);
        assert(size == 24000 / 8 * 40 / 1000);
    }

    sc_microphone_encoder_destroy(&encoder);
}

static void test_max_bit_rate(void) {
    struct sc_microphone_encoder encoder;
    bool ok = sc_microphone_encoder_init(&encoder, 256000);
    assert(ok);

    int16_t samples[SC_MICROPHONE_ENCODER_FRAME_SAMPLES];
    uint8_t packet[SC_MICROPHONE_ENCODER_MAX_PACKET_SIZE];
    fill(samples, 0);

    size_t size = sc_microphone_encoder_encode(&encoder, samples, packet);
    assert(size == 256000 / 8 * 40 / 1000);
    assert(size <= sizeof(packet));

    sc_microphone_encoder_destroy(&encoder);
}

int main(int argc, char *argv[]) {
    (void) argc;
    (void) argv;

    test_constant_packet_size();
    test_max_bit_rate();

    return 0;
}
