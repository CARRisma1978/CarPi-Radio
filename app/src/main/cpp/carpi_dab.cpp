// JNI bridge between CarPi Radio (Kotlin, dab/DabNative.kt) and the welle.io DAB decoder.
//
// The FM engine (RadioEngine.kt) owns the rtl_tcp connection to the SDR driver.
// In DAB mode it sets 2.048 MS/s and passes the raw 8-bit IQ bytes here with
// push(); JniInput hands them to welle.io's RadioReceiver.
//
// Step 2: scanChannel() checks one Band III channel and returns what it found.
#include <jni.h>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "channels.h"
#include "ensemble_wait.h"
#include "radio-controller.h"
#include "radio-receiver.h"
#include "ringbuffer.h"

#ifdef __ANDROID__
#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "CarPiRadio", __VA_ARGS__)
#else
#define LOGI(...) (std::printf(__VA_ARGS__), std::printf("\n"))
#endif

using namespace std::chrono;

// ---- Input: raw rtl_tcp bytes pushed from Kotlin ----------------------------
class JniInput : public InputInterface {
public:
    RingBuffer<uint8_t> buf{1u << 23};   // 8 MB = 2 s at 2.048 MS/s
    std::atomic<int> freq{0};

    void push(const uint8_t* data, int len) { buf.putDataIntoBuffer(data, len); }

    void setFrequency(int f) override { freq = f; }
    int getFrequency() const override { return freq; }
    bool is_ok() override { return true; }
    bool restart() override { return true; }
    void stop() override {}
    void reset() override { buf.FlushRingBuffer(); }
    int32_t getSamples(DSPCOMPLEX* v, int32_t size) override {
        std::vector<uint8_t> tmp(2 * size);
        int32_t got = buf.getDataFromBuffer(tmp.data(), 2 * size) / 2;
        for (int32_t i = 0; i < got; i++)
            v[i] = DSPCOMPLEX((tmp[2 * i] - 128.0f) / 128.0f, (tmp[2 * i + 1] - 128.0f) / 128.0f);
        return got;
    }
    std::vector<DSPCOMPLEX> getSpectrumSamples(int) override { return {}; }
    int32_t getSamplesToRead() override { return buf.GetRingBufferReadAvailable() / 2; }
    float setGain(int) override { return 0; }
    float getGain() const override { return 0; }
    int getGainCount() override { return 0; }
    void setAgc(bool) override {}
    std::string getDescription() override { return "CarPi Radio rtl_tcp feed"; }
};

// ---- Controller: collects what the decoder reports ---------------------------
class Controller : public RadioControllerInterface {
public:
    std::atomic<int> signal{-1};        // -1 unknown, 0 none, 1 present
    std::atomic<bool> synced{false};
    std::atomic<float> snr{0};
    std::atomic<int> fibOk{0}, fibBad{0};

    void clear() { signal = -1; synced = false; snr = 0; fibOk = 0; fibBad = 0; }

    void onSNR(float s) override { snr = s; }
    void onFrequencyCorrectorChange(int, int) override {}
    void onSyncChange(char s) override { synced = s != 0; }
    void onSignalPresence(bool s) override { signal = s ? 1 : 0; }
    void onServiceDetected(uint32_t) override {}
    void onNewEnsemble(uint16_t) override {}
    void onSetEnsembleLabel(DabLabel&) override {}
    void onDateTimeUpdate(const dab_date_time_t&) override {}
    void onFIBDecodeSuccess(bool ok, const uint8_t*) override { (ok ? fibOk : fibBad)++; }
    void onNewImpulseResponse(std::vector<float>&&) override {}
    void onConstellationPoints(std::vector<DSPCOMPLEX>&&) override {}
    void onNewNullSymbol(std::vector<DSPCOMPLEX>&&) override {}
    void onTIIMeasurement(tii_measurement_t&&) override {}
    void onMessage(message_level_t, const std::string& t, const std::string& t2) override {
        LOGI("dab message: %s %s", t.c_str(), t2.c_str());
    }
};

static JniInput g_input;
static Controller g_ctl;
static std::atomic<bool> g_cancel{false};
static std::mutex g_scanLock;

static bool waitFor(const std::function<bool()>& done, int ms) {
    auto end = steady_clock::now() + milliseconds(ms);
    while (steady_clock::now() < end) {
        if (done()) return true;
        if (g_cancel) return false;
        std::this_thread::sleep_for(milliseconds(50));
    }
    return done();
}

static std::string hex(uint32_t v) { char b[16]; std::snprintf(b, sizeof b, "%X", v); return b; }

// ---- JNI ---------------------------------------------------------------------
#define JNI(type, name) extern "C" JNIEXPORT type JNICALL Java_io_github_carrisma1978_carpiradio_dab_DabNative_##name

JNI(jstring, version)(JNIEnv* env, jobject) {
    std::string v = std::string("welle.io ") + GITHASH;
    return env->NewStringUTF(v.c_str());
}

// "38 channels 5A 174.928 MHz .. 13F 239.200 MHz"
JNI(jstring, channelSummary)(JNIEnv* env, jobject) {
    Channels ch;
    std::string first = "5A";
    ch.getFrequency(first);                 // selects index 0
    std::string last = first, next;
    int count = 1;
    while (!(next = ch.getNextChannel()).empty()) { last = next; count++; }
    char buf[128];
    std::snprintf(buf, sizeof buf, "%d channels %s %.3f MHz .. %s %.3f MHz", count,
                  first.c_str(), ch.getFrequency(first) / 1e6, last.c_str(), ch.getFrequency(last) / 1e6);
    return env->NewStringUTF(buf);
}

// Band III channel names in order (5A .. 13F), joined by spaces.
JNI(jstring, channelNames)(JNIEnv* env, jobject) {
    Channels ch;
    std::string all = "5A", next;
    ch.getFrequency(all);
    while (!(next = ch.getNextChannel()).empty()) all += " " + next;
    return env->NewStringUTF(all.c_str());
}

JNI(jint, channelFrequency)(JNIEnv* env, jobject, jstring name) {
    const char* n = env->GetStringUTFChars(name, nullptr);
    Channels ch;
    int f = ch.getFrequency(n);
    env->ReleaseStringUTFChars(name, n);
    return f;
}

// Raw rtl_tcp bytes (I,Q unsigned 8-bit) from the FM engine's read loop.
JNI(void, push)(JNIEnv* env, jobject, jbyteArray data, jint len) {
    jbyte* p = env->GetByteArrayElements(data, nullptr);
    g_input.push(reinterpret_cast<uint8_t*>(p), len);
    env->ReleaseByteArrayElements(data, p, JNI_ABORT);
}

JNI(void, cancel)(JNIEnv*, jobject) { g_cancel = true; }

// Check the channel the tuner is on now (Kotlin has tuned it and waited for the
// old samples to clear). Returns "" when there is no DAB signal, otherwise one line:
// "ensemble 'NAME' EId C1CE snr 9.1 fib 120/3 services 25: 'BBC Radio 1' C221; ..."
std::string scanChannelCore(int freqHz) {
    std::lock_guard<std::mutex> lock(g_scanLock);
    g_cancel = false;
    g_ctl.clear();
    g_input.setFrequency(freqHz);
    g_input.reset();

    std::string result;
    {
        RadioReceiverOptions rro;
        RadioReceiver rx(g_ctl, g_input, rro);
        rx.restart(true);   // scan mode: reports signal presence quickly

        // Signal present or not: welle.io decides within about 5 frames (0.5 s).
        waitFor([] { return g_ctl.signal.load() != -1; }, 3000);
        if (g_ctl.signal.load() == 1) {
            waitFor([&] { return !rx.getServiceList().empty(); }, 8000);
            if (!g_cancel && !rx.getServiceList().empty())
                wait_for_complete_ensemble(rx, [] { return g_cancel.load(); });

            auto services = rx.getServiceList();
            char head[200];
            std::snprintf(head, sizeof head, "ensemble '%s' EId %s snr %.1f fib %d/%d services %zu:",
                          rx.getEnsembleLabel().utf8_label().c_str(), hex(rx.getEnsembleId()).c_str(),
                          g_ctl.snr.load(), g_ctl.fibOk.load(), g_ctl.fibBad.load(), services.size());
            result = head;
            for (size_t i = 0; i < services.size(); i++) {
                const auto& s = services[i];
                result += (i ? "; '" : " '") + s.serviceLabel.utf8_label() + "' " + hex(s.serviceId);
            }
        }
        rx.stop();
    }
    return result;
}

JNI(jstring, scanChannel)(JNIEnv* env, jobject, jint freqHz) {
    return env->NewStringUTF(scanChannelCore(freqHz).c_str());
}

// For host tests (not used by the app).
void pushCore(const uint8_t* d, int n) { g_input.push(d, n); }
