// JNI bridge between CarPi Radio (Kotlin, dab/DabNative.kt) and the welle.io DAB decoder.
//
// The FM engine (RadioEngine.kt) owns the rtl_tcp connection to the SDR driver.
// In DAB mode it sets 2.048 MS/s and passes the raw 8-bit IQ bytes here with
// push(); JniInput hands them to welle.io's RadioReceiver.
//
// Step 2: scanChannel() checks one Band III channel and returns what it found.
#include <jni.h>
#include <algorithm>
#include <atomic>
#include <cmath>
#include <chrono>
#include <cstdio>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <utility>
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

    // Diagnostics for the current scan window (reset by clearStats).
    std::atomic<int64_t> bytes{0}, clipped{0}, firstNs{0}, lastNs{0};
    std::atomic<double> sumSq{0}, sumI{0}, sumQ{0};

    void clearStats() { totalSamples = 0; bytes = 0; clipped = 0; firstNs = 0; lastNs = 0; sumSq = 0; sumI = 0; sumQ = 0; }

    void push(const uint8_t* data, int len) {
        int64_t now = duration_cast<nanoseconds>(steady_clock::now().time_since_epoch()).count();
        if (firstNs == 0) firstNs = now; else bytes += len;   // rate counted between pushes
        lastNs = now;
        int64_t clip = 0; double sq = 0, si = 0, sq_ = 0;
        for (int i = 0; i + 1 < len; i += 2) {
            int a = data[i], b = data[i + 1];
            if (a == 0 || a == 255 || b == 0 || b == 255) clip++;
            float x = (a - 127.5f) / 128.0f, y = (b - 127.5f) / 128.0f;
            sq += x * x + y * y; si += x; sq_ += y;
        }
        clipped += clip;
        totalSamples += len / 2;
        sumSq = sumSq + sq; sumI = sumI + si; sumQ = sumQ + sq_;
        buf.putDataIntoBuffer(data, len);
    }

    // "rate 2048 kS/s rms 0.21 dc 0.01/-0.00 clip 0.00%"
    std::string stats() {
        double secs = (lastNs - firstNs) / 1e9;
        int64_t b = bytes;
        double n;
        char out[160];
        // samples used for level/clip: everything pushed since clearStats
        n = std::max<double>(1.0, (double)totalSamples);
        std::snprintf(out, sizeof out, "rate %.0f kS/s rms %.3f dc %.3f/%.3f clip %.2f%%",
                      secs > 0 ? b / 2 / secs / 1e3 : 0.0, std::sqrt(sumSq / n),
                      sumI / n, sumQ / n, 100.0 * clipped / n);
        return out;
    }
    std::atomic<int64_t> totalSamples{0};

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

static std::string trim(const std::string& s) {
    size_t a = s.find_first_not_of(' '), b = s.find_last_not_of(' ');
    return a == std::string::npos ? "" : s.substr(a, b - a + 1);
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

// Level check for the gain control: discards what is buffered, collects for ms
// milliseconds and returns {rms, clipped fraction}. Nothing goes to a decoder.
std::pair<float, float> measureCore(int ms) {
    g_input.reset();
    g_input.clearStats();
    std::this_thread::sleep_for(milliseconds(ms));
    double n = std::max<double>(1.0, (double)g_input.totalSamples.load());
    float rms = (float)std::sqrt(g_input.sumSq.load() / n);
    float clip = (float)(g_input.clipped.load() / n);
    g_input.reset();
    return {rms, clip};
}

JNI(jfloatArray, measure)(JNIEnv* env, jobject, jint ms) {
    auto r = measureCore(ms);
    jfloat v[2] = {r.first, r.second};
    jfloatArray a = env->NewFloatArray(2);
    env->SetFloatArrayRegion(a, 0, 2, v);
    return a;
}

// Check the channel the tuner is on now (Kotlin has tuned it and waited for the
// old samples to clear). Returns "" when there is no DAB signal, otherwise one line:
// "ensemble 'NAME' EId C1CE snr 9.1 fib 120/3 services 25: 'BBC Radio 1' C221; ..."
std::string scanChannelCore(int freqHz) {
    std::lock_guard<std::mutex> lock(g_scanLock);
    g_cancel = false;
    g_ctl.clear();
    g_input.setFrequency(freqHz);
    g_input.reset();
    g_input.clearStats();

    std::string result;
    {
        RadioReceiverOptions rro;
        RadioReceiver rx(g_ctl, g_input, rro);
        rx.restart(true);   // scan mode: reports signal presence quickly

        // Signal present or not: welle.io decides within about 5 frames (0.5 s).
        waitFor([] { return g_ctl.signal.load() != -1; }, 3000);
        // welle.io's signal detection also fires on some empty channels (build 19:
        // 28 false hits, all with 0 good FIBs), so a channel only counts once a
        // FIB has passed its CRC.
        bool fibSeen = g_ctl.signal.load() == 1 &&
                       waitFor([] { return g_ctl.fibOk.load() > 0; }, 4000);
        if (fibSeen) {
            waitFor([&] { return !rx.getServiceList().empty(); }, 8000);
            if (!g_cancel && !rx.getServiceList().empty())
                wait_for_complete_ensemble(rx, [] { return g_cancel.load(); });

            auto services = rx.getServiceList();
            char head[200];
            std::snprintf(head, sizeof head, "ensemble '%s' EId %s snr %.1f fib %d/%d services %zu:",
                          trim(rx.getEnsembleLabel().utf8_label()).c_str(), hex(rx.getEnsembleId()).c_str(),
                          g_ctl.snr.load(), g_ctl.fibOk.load(), g_ctl.fibBad.load(), services.size());
            result = head;
            for (size_t i = 0; i < services.size(); i++) {
                const auto& s = services[i];
                result += (i ? "; '" : " '") + trim(s.serviceLabel.utf8_label()) + "' " + hex(s.serviceId);
            }
        }
        rx.stop();
    }
    // Always report the input check, also for "no signal" (Kotlin: before the first ';;').
    char diag[200];
    std::snprintf(diag, sizeof diag, "%s sync %d snr %.1f fib %d/%d", g_input.stats().c_str(),
                  g_ctl.signal.load(), g_ctl.snr.load(), g_ctl.fibOk.load(), g_ctl.fibBad.load());
    return std::string(diag) + ";;" + result;
}

JNI(jstring, scanChannel)(JNIEnv* env, jobject, jint freqHz) {
    return env->NewStringUTF(scanChannelCore(freqHz).c_str());
}

// For host tests (not used by the app).
void pushCore(const uint8_t* d, int n) { g_input.push(d, n); }
