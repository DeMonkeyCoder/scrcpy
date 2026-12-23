#include "microphone.h"

#include <assert.h>
#include <stdint.h>
#include <SDL3/SDL_error.h>
#include <SDL3/SDL_hints.h>

#include "util/binary.h"
#include "util/log.h"

// The format expected by the server: raw 16-bit little-endian, mono
#define SC_MICROPHONE_SAMPLE_RATE 48000
#define SC_MICROPHONE_BYTES_PER_MS (SC_MICROPHONE_SAMPLE_RATE / 1000 * 2)

// Capture blocks of 10ms
#define SC_MICROPHONE_BLOCK_SAMPLES "480"
#define SC_MICROPHONE_BLOCK_SIZE (10 * SC_MICROPHONE_BYTES_PER_MS)

// Encoded packets are prefixed by their size
#define SC_MICROPHONE_PACKET_HEADER_SIZE 2

// If more audio is pending (because the connection is stalled), drop it to keep
// the latency low
#define SC_MICROPHONE_MAX_PENDING_SIZE (100 * SC_MICROPHONE_BYTES_PER_MS)

// Called from an SDL thread which must not be blocked, so let another thread
// send the audio samples
static void SDLCALL
sc_microphone_stream_callback(void *userdata, SDL_AudioStream *stream,
                              int additional_amount, int total_amount) {
    (void) additional_amount;
    (void) total_amount;

    struct sc_microphone *mic = userdata;

    if (SDL_GetAudioStreamAvailable(stream) > SC_MICROPHONE_MAX_PENDING_SIZE) {
        LOGD("Microphone audio is not sent fast enough, dropping samples");
        SDL_ClearAudioStream(stream);
    }

    sc_mutex_lock(&mic->mutex);
    mic->data_available = true;
    sc_cond_signal(&mic->cond);
    sc_mutex_unlock(&mic->mutex);
}

bool
sc_microphone_init(struct sc_microphone *mic, sc_socket socket,
                   uint32_t bit_rate,
                   const struct sc_microphone_callbacks *cbs,
                   void *cbs_userdata) {
    mic->encode = bit_rate;
    if (mic->encode
            && !sc_microphone_encoder_init(&mic->encoder, bit_rate)) {
        return false;
    }

    bool ok = sc_mutex_init(&mic->mutex);
    if (!ok) {
        goto error_destroy_encoder;
    }

    ok = sc_cond_init(&mic->cond);
    if (!ok) {
        goto error_destroy_mutex;
    }

    mic->socket = socket;
    mic->data_available = false;
    mic->stopped = false;

    assert(cbs && cbs->on_ended);
    mic->cbs = cbs;
    mic->cbs_userdata = cbs_userdata;

    if (!SDL_SetHint(SDL_HINT_AUDIO_DEVICE_SAMPLE_FRAMES,
                     SC_MICROPHONE_BLOCK_SAMPLES)) {
        LOGW("Could not set microphone buffer size");
    }

    const SDL_AudioSpec spec = {
        .freq = SC_MICROPHONE_SAMPLE_RATE,
        // The encoder expects samples in native byte order
        .format = mic->encode ? SDL_AUDIO_S16 : SDL_AUDIO_S16LE,
        .channels = 1,
    };

    // The device is paused until sc_microphone_start()
    mic->stream =
        SDL_OpenAudioDeviceStream(SDL_AUDIO_DEVICE_DEFAULT_RECORDING, &spec,
                                  sc_microphone_stream_callback, mic);
    if (!mic->stream) {
        LOGE("Could not open microphone: %s", SDL_GetError());
        goto error_destroy_cond;
    }

    return true;

error_destroy_cond:
    sc_cond_destroy(&mic->cond);
error_destroy_mutex:
    sc_mutex_destroy(&mic->mutex);
error_destroy_encoder:
    if (mic->encode) {
        sc_microphone_encoder_destroy(&mic->encoder);
    }

    return false;
}

void
sc_microphone_destroy(struct sc_microphone *mic) {
    // Also close the audio device
    SDL_DestroyAudioStream(mic->stream);
    sc_cond_destroy(&mic->cond);
    sc_mutex_destroy(&mic->mutex);
    if (mic->encode) {
        sc_microphone_encoder_destroy(&mic->encoder);
    }
}

static bool
sc_microphone_send(struct sc_microphone *mic, const void *buf, size_t len) {
    ssize_t w = net_send_all(mic->socket, buf, len);
    if (w < 0 || (size_t) w != len) {
        LOGD("Microphone stopped (socket closed)");
        return false;
    }

    return true;
}

static int
run_microphone(void *data) {
    struct sc_microphone *mic = data;

    int16_t block[SC_MICROPHONE_ENCODER_FRAME_SAMPLES];
    static_assert(sizeof(block) >= SC_MICROPHONE_BLOCK_SIZE,
                  "Block size too small");
    // Raw audio is sent immediately, but only full frames can be encoded
    int block_size = mic->encode ? (int) sizeof(block)
                                 : SC_MICROPHONE_BLOCK_SIZE;
    int block_len = 0;

    uint8_t packet[SC_MICROPHONE_PACKET_HEADER_SIZE
                 + SC_MICROPHONE_ENCODER_MAX_PACKET_SIZE];
    bool error = false;

    for (;;) {
        int len = SDL_GetAudioStreamData(mic->stream,
                                         (uint8_t *) block + block_len,
                                         block_size - block_len);
        if (len < 0) {
            LOGE("Could not read microphone: %s", SDL_GetError());
            error = true;
            break;
        }

        if (len && !mic->encode) {
            if (!sc_microphone_send(mic, block, len)) {
                break;
            }
            continue;
        }

        if (len) {
            block_len += len;
            if (block_len < block_size) {
                continue;
            }
            block_len = 0;

            size_t size = sc_microphone_encoder_encode(&mic->encoder, block,
                packet + SC_MICROPHONE_PACKET_HEADER_SIZE);
            if (!size) {
                error = true;
                break;
            }

            // Send the header and the packet at once
            sc_write16be(packet, size);
            size += SC_MICROPHONE_PACKET_HEADER_SIZE;
            if (!sc_microphone_send(mic, packet, size)) {
                break;
            }
            continue;
        }

        // All available samples have been sent
        sc_mutex_lock(&mic->mutex);
        while (!mic->stopped && !mic->data_available) {
            sc_cond_wait(&mic->cond, &mic->mutex);
        }
        mic->data_available = false;
        bool stopped = mic->stopped;
        sc_mutex_unlock(&mic->mutex);

        if (stopped) {
            LOGD("Microphone stopped");
            break;
        }
    }

    mic->cbs->on_ended(mic, error, mic->cbs_userdata);

    return 0;
}

bool
sc_microphone_start(struct sc_microphone *mic) {
    LOGD("Starting microphone thread");

    bool ok = sc_thread_create(&mic->thread, run_microphone, "scrcpy-mic", mic);
    if (!ok) {
        LOGE("Could not start microphone thread");
        return false;
    }

    ok = SDL_ResumeAudioStreamDevice(mic->stream);
    if (!ok) {
        LOGE("Could not start microphone: %s", SDL_GetError());
        sc_microphone_stop(mic);
        sc_microphone_join(mic);
        return false;
    }

    return true;
}

void
sc_microphone_stop(struct sc_microphone *mic) {
    sc_mutex_lock(&mic->mutex);
    mic->stopped = true;
    sc_cond_signal(&mic->cond);
    sc_mutex_unlock(&mic->mutex);
}

void
sc_microphone_join(struct sc_microphone *mic) {
    sc_thread_join(&mic->thread, NULL);
}
