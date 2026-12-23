#include "microphone_encoder.h"

#include <assert.h>
#include <string.h>
#include <libavutil/channel_layout.h>
#include <libavutil/opt.h>

#include "util/log.h"

bool
sc_microphone_encoder_init(struct sc_microphone_encoder *encoder,
                           uint32_t bit_rate) {
    // Do not use the native FFmpeg OPUS encoder, it is not suitable for speech
    const AVCodec *codec = avcodec_find_encoder_by_name("libopus");
    if (!codec) {
        LOGE("OPUS encoder not found (FFmpeg must be built with libopus)");
        return false;
    }

    AVCodecContext *ctx = avcodec_alloc_context3(codec);
    if (!ctx) {
        LOG_OOM();
        return false;
    }

    ctx->sample_rate = 48000;
    ctx->sample_fmt = AV_SAMPLE_FMT_S16;
    ctx->ch_layout = (AVChannelLayout) AV_CHANNEL_LAYOUT_MONO;
    ctx->bit_rate = bit_rate;

    av_opt_set(ctx->priv_data, "application", "voip", 0);
    av_opt_set(ctx->priv_data, "frame_duration", "40", 0);
    // Use a constant bit rate, so that the device can determine the duration of
    // the pending audio from its size
    av_opt_set(ctx->priv_data, "vbr", "off", 0);

    if (avcodec_open2(ctx, codec, NULL) < 0) {
        LOGE("Could not open OPUS encoder");
        goto error_free_context;
    }
    assert(ctx->frame_size == SC_MICROPHONE_ENCODER_FRAME_SAMPLES);

    AVFrame *frame = av_frame_alloc();
    if (!frame) {
        LOG_OOM();
        goto error_free_context;
    }

    frame->format = ctx->sample_fmt;
    frame->sample_rate = ctx->sample_rate;
    frame->ch_layout = ctx->ch_layout;
    frame->nb_samples = SC_MICROPHONE_ENCODER_FRAME_SAMPLES;
    if (av_frame_get_buffer(frame, 0) < 0) {
        LOG_OOM();
        goto error_free_frame;
    }

    AVPacket *packet = av_packet_alloc();
    if (!packet) {
        LOG_OOM();
        goto error_free_frame;
    }

    encoder->ctx = ctx;
    encoder->frame = frame;
    encoder->packet = packet;

    return true;

error_free_frame:
    av_frame_free(&frame);
error_free_context:
    avcodec_free_context(&ctx);

    return false;
}

void
sc_microphone_encoder_destroy(struct sc_microphone_encoder *encoder) {
    // Drain the encoder to avoid a FFmpeg warning on close
    if (!avcodec_send_frame(encoder->ctx, NULL)) {
        while (!avcodec_receive_packet(encoder->ctx, encoder->packet)) {
            av_packet_unref(encoder->packet);
        }
    }

    av_packet_free(&encoder->packet);
    av_frame_free(&encoder->frame);
    avcodec_free_context(&encoder->ctx);
}

size_t
sc_microphone_encoder_encode(struct sc_microphone_encoder *encoder,
                             const int16_t *samples, uint8_t *buf) {
    AVFrame *frame = encoder->frame;
    AVPacket *packet = encoder->packet;

    // The encoder may have kept a reference to the previous frame
    if (av_frame_make_writable(frame) < 0) {
        LOG_OOM();
        return 0;
    }

    memcpy(frame->data[0], samples,
           SC_MICROPHONE_ENCODER_FRAME_SAMPLES * sizeof(*samples));

    int ret = avcodec_send_frame(encoder->ctx, frame);
    if (ret < 0) {
        LOGE("Could not send microphone frame to encoder: %d", ret);
        return 0;
    }

    // The OPUS encoder always produces exactly one packet per frame
    ret = avcodec_receive_packet(encoder->ctx, packet);
    if (ret < 0) {
        LOGE("Could not encode microphone frame: %d", ret);
        return 0;
    }

    size_t size = packet->size;
    if (!size || size > SC_MICROPHONE_ENCODER_MAX_PACKET_SIZE) {
        LOGE("Unexpected microphone packet size: %d", packet->size);
        av_packet_unref(packet);
        return 0;
    }

    memcpy(buf, packet->data, size);
    av_packet_unref(packet);

    return size;
}
