#include <jni.h>
#include <stdint.h>
#include <string.h>

#include <audio_processing.h>

using webrtc::AudioProcessing;
using webrtc::StreamConfig;

namespace {
struct Echo {
    AudioProcessing *apm;
    StreamConfig config;
};
}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_me_phh_sip_EchoCanceller_create(JNIEnv *, jobject, jint rate) {
    AudioProcessing *apm = webrtc::AudioProcessingBuilder().Create();
    if (!apm) return 0;

    AudioProcessing::Config config;
    config.echo_canceller.enabled = true;
    config.echo_canceller.mobile_mode = false;
    config.noise_suppression.enabled = true;
    config.noise_suppression.level = AudioProcessing::Config::NoiseSuppression::kModerate;
    config.residual_echo_detector.enabled = false;
    apm->ApplyConfig(config);
    return reinterpret_cast<jlong>(new Echo{apm, StreamConfig(rate, 1)});
}

/* Both hold the same time of 16 bit samples, a multiple of 10 ms. mic is replaced. */
extern "C" JNIEXPORT void JNICALL
Java_me_phh_sip_EchoCanceller_process(JNIEnv *env, jobject, jlong handle, jbyteArray mic,
                                      jbyteArray played, jint length) {
    Echo *echo = reinterpret_cast<Echo *>(handle);
    const size_t frames = echo->config.num_frames();
    const jint bytes = frames * sizeof(int16_t);
    int16_t near[480], far[480];

    if (frames > 480) return;
    for (jint pos = 0; pos + bytes <= length; pos += bytes) {
        env->GetByteArrayRegion(played, pos, bytes, reinterpret_cast<jbyte *>(far));
        env->GetByteArrayRegion(mic, pos, bytes, reinterpret_cast<jbyte *>(near));
        if (env->ExceptionCheck()) return;
        echo->apm->ProcessReverseStream(far, echo->config, echo->config, far);
        if (echo->apm->ProcessStream(near, echo->config, echo->config, near) == 0)
            env->SetByteArrayRegion(mic, pos, bytes, reinterpret_cast<jbyte *>(near));
    }
}

extern "C" JNIEXPORT void JNICALL
Java_me_phh_sip_EchoCanceller_destroy(JNIEnv *, jobject, jlong handle) {
    Echo *echo = reinterpret_cast<Echo *>(handle);
    delete echo->apm;
    delete echo;
}
