// JNI bridge between CarPi Radio (Kotlin, DabNative.kt) and the welle.io DAB decoder.
// Step 1: proves the decoder library builds and loads. Later steps add
// scanning, playback and announcements.
#include <jni.h>
#include <string>
#include "channels.h"

#ifdef __ANDROID__
#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "CarPiRadio", __VA_ARGS__)
#else
#include <cstdio>
#define LOGI(...) (std::printf(__VA_ARGS__), std::printf("\n"))
#endif

extern "C" JNIEXPORT jstring JNICALL
Java_io_github_carrisma1978_carpiradio_dab_DabNative_version(JNIEnv* env, jobject) {
    std::string v = std::string("welle.io ") + GITHASH;
    return env->NewStringUTF(v.c_str());
}

// Number of DAB channels in welle.io's Band III table and the first/last,
// e.g. "38 channels 5A 174.928 MHz .. 13F 239.200 MHz".
extern "C" JNIEXPORT jstring JNICALL
Java_io_github_carrisma1978_carpiradio_dab_DabNative_channelSummary(JNIEnv* env, jobject) {
    Channels ch;
    std::string first = "5A";
    ch.getFrequency(first);                 // selects index 0
    std::string last = first, next;
    int count = 1;
    while (!(next = ch.getNextChannel()).empty()) { last = next; count++; }
    char buf[128];
    std::snprintf(buf, sizeof buf, "%d channels %s %.3f MHz .. %s %.3f MHz", count,
                  first.c_str(), ch.getFrequency(first) / 1e6,
                  last.c_str(), ch.getFrequency(last) / 1e6);
    return env->NewStringUTF(buf);
}
