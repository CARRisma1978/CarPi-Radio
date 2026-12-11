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
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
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
        int32_t room = buf.GetRingBufferWriteAvailable();
        if (len > room) dropped += len - room;     // decoder too slow: IQ lost
        buf.putDataIntoBuffer(data, len);
        if (capActive) {
            std::lock_guard<std::mutex> l(capLock);
            size_t take = std::min<size_t>(len, capWant - cap.size());
            cap.insert(cap.end(), data, data + take);
            if (cap.size() >= capWant) capActive = false;
        }
    }

    // TEST: raw IQ capture (u8 pairs as received from rtl_tcp)
    std::atomic<bool> capActive{false};
    std::mutex capLock;
    std::vector<uint8_t> cap;
    size_t capWant = 0;
    void startCapture(size_t bytes) {
        std::lock_guard<std::mutex> l(capLock);
        cap.clear(); cap.reserve(bytes); capWant = bytes; capActive = true;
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
    std::atomic<int64_t> dropped{0};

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

// ---- Playback ------------------------------------------------------------------
// One programme at a time. Audio arrives as interleaved stereo int16 at 48, 32 or
// 24 kHz and is converted to 48 kHz stereo (what the FM AudioTrack plays).
class Player : public ProgrammeHandlerInterface {
public:
    RingBuffer<int16_t> pcm{1u << 18};      // 2.7 s of 48 kHz stereo
    std::atomic<bool> primed{false};
    std::atomic<int> rate{0}, frameErrors{0}, aacErrors{0}, rsErrors{0};
    std::atomic<int64_t> produced{0};     // 48 kHz stereo samples decoded
    std::mutex textLock;
    std::string dls, mode;

    // TEST: the first 30 s of decoded audio go to <dumpDir>/dab.wav (48 kHz stereo).
    std::string wavPath;
    FILE* wav = nullptr;
    int64_t wavBytes = 0;
    static constexpr int64_t WAV_MAX = 48000LL * 4 * 30;

    void openWav(const std::string& path) {
        closeWav();
        wavPath = path;
        wav = std::fopen(path.c_str(), "wb");
        wavBytes = 0;
        if (wav) writeWavHeader();
    }
    void closeWav() {
        if (!wav) return;
        std::fseek(wav, 0, SEEK_SET);
        writeWavHeader();
        std::fclose(wav);
        wav = nullptr;
    }
    void writeWavHeader() {
        auto u32 = [&](uint32_t v) { std::fwrite(&v, 4, 1, wav); };
        auto u16 = [&](uint16_t v) { std::fwrite(&v, 2, 1, wav); };
        std::fwrite("RIFF", 1, 4, wav); u32((uint32_t)(36 + wavBytes));
        std::fwrite("WAVEfmt ", 1, 8, wav); u32(16); u16(1); u16(2); u32(48000); u32(48000 * 4); u16(4); u16(16);
        std::fwrite("data", 1, 4, wav); u32((uint32_t)wavBytes);
        std::fseek(wav, 0, SEEK_END);
    }
    void store(const int16_t* d, size_t n) {
        produced += n;
        keepReal(d, n);
        lag -= (int64_t)(n / 2);
        pcm.putDataIntoBuffer(d, (int32_t)n);
        if (wav && wavBytes < WAV_MAX) {
            size_t bytes = std::min<int64_t>(n * 2, WAV_MAX - wavBytes) & ~(size_t)3;
            std::fwrite(d, 1, bytes, wav);
            wavBytes += bytes;
            if (wavBytes >= WAV_MAX) closeWav();
        }
    }

    void clear() {
        closeWav();
        pcm.FlushRingBuffer(); primed = false; produced = 0; rate = 0; frameErrors = 0; aacErrors = 0; rsErrors = 0;
        std::lock_guard<std::mutex> l(textLock); dls.clear(); mode.clear();
        pos = 0; lastL = lastR = 0;
        resetConceal();
    }

    void onNewAudio(std::vector<int16_t>&& a, int sr, const std::string& m) override {
        if (rate != sr) { rate = sr; std::lock_guard<std::mutex> l(textLock); mode = m; }
        mp2 = m.rfind("MPEG", 0) == 0;
        if (!audioStarted) { audioStarted = true; lag = 0; histN = 0; }
        if (sr == 48000 || sr <= 0) { store(a.data(), a.size()); return; }
        // Linear interpolation to 48 kHz.
        size_t frames = a.size() / 2;
        double step = sr / 48000.0;
        std::vector<int16_t> out;
        out.reserve((size_t)(frames / step + 2) * 2);
        while (pos < frames) {
            size_t i = (size_t)pos;
            double f = pos - i;
            int16_t l0 = i == 0 ? lastL : a[2 * (i - 1)], r0 = i == 0 ? lastR : a[2 * (i - 1) + 1];
            int16_t l1 = a[2 * i], r1 = a[2 * i + 1];
            out.push_back((int16_t)(l0 + (l1 - l0) * f));
            out.push_back((int16_t)(r0 + (r1 - r0) * f));
            pos += step;
        }
        pos -= frames;
        if (frames) { lastL = a[2 * (frames - 1)]; lastR = a[2 * (frames - 1) + 1]; }
        store(out.data(), out.size());
    }
    void onFrameErrors(int e) override { frameErrors = e; }
    void onRsErrors(bool, int n) override { rsErrors = n; }
    void onAacErrors(int e) override { aacErrors = e; }
    void onNewDynamicLabel(const std::string& l) override {
        std::lock_guard<std::mutex> g(textLock); dls = trim(l);
    }
    // Slideshow (MOT): the latest slide, JPEG or PNG bytes. Kotlin polls slideVersion.
    std::mutex slideLock;
    std::vector<uint8_t> slide;
    std::atomic<int> slideVersion{0};
    void onMOT(const mot_file_t& f) override {
        if (f.data.empty()) return;
        { std::lock_guard<std::mutex> g(slideLock); slide = f.data; }
        slideVersion++;
        LOGI("dab slide: %zu bytes type %d '%s'", f.data.size(), f.content_sub_type, f.content_name.c_str());
    }
    void clearSlide() {
        { std::lock_guard<std::mutex> g(slideLock); slide.clear(); }
        slideVersion++;
    }
    void onPADLengthError(size_t, size_t) override {}

    // ---- Build 47: lost-frame concealment ------------------------------------------
    // The decoder is fed once per CIF (24 ms of air time). A frame lost to a reception
    // error (MP2 CRC, AAC/RS failure, broken header) produced no audio, so the stream got
    // 24 ms shorter each time; the AudioTrack's buffer drained until it ran dry (the "mini
    // pauses", AudioTrack underruns in error bursts). Now the audio due per CIF is
    // counted, and when it falls behind by more than the codec's normal rhythm the gap is
    // filled: the last real 24 ms played backwards then forwards (starts exactly where the
    // real audio stopped, so no click), fading to silence over 48 ms; the next real audio
    // fades in over 5 ms.
    std::atomic<int64_t> concealed{0};     // 48 kHz stereo samples inserted (log)
    void onSubchannelFrame() override {
        if (!audioStarted) return;
        lag += FRAME;
        int64_t floor = lag;
        for (int i = 0; i < histN; i++) floor = std::min(floor, hist[i]);
        // normal rhythm: MP2 48 kHz 1 frame per CIF, MP2 24 kHz 1 frame per 2 CIFs,
        // DAB+ one 120 ms superframe per 5 CIFs
        int64_t tol = mp2 ? (rate.load() < 48000 ? 2 * FRAME : FRAME) : 5 * FRAME;
        if (lag - floor >= tol) {
            conceal((size_t)(lag - floor));
            lag = floor;
        }
        if (lag < 0) lag = 0;            // ahead (decoder burst): nothing to fill
        hist[histPos] = lag; histPos = (histPos + 1) % HIST;
        if (histN < HIST) histN++;
    }

private:
    double pos = 0;
    int16_t lastL = 0, lastR = 0;

    static constexpr int64_t FRAME = 1152;        // 24 ms at 48 kHz
    static constexpr int HIST = 50;               // 1.2 s of CIFs
    static constexpr size_t FADE_OUT = 2304;      // 48 ms
    static constexpr size_t FADE_IN = 240;        // 5 ms
    bool audioStarted = false, mp2 = true;
    int64_t lag = 0;                              // audio due minus audio produced (48 kHz frames)
    int64_t hist[HIST] = {};
    int histPos = 0, histN = 0;
    int16_t last[FRAME * 2] = {};                 // last 24 ms of real audio (stereo)
    size_t lastN = 0;                             // frames valid in last[]
    size_t fadeIn = 0;                            // frames of fade-in still to apply

    void resetConceal() {
        audioStarted = false; lag = 0; histPos = histN = 0; lastN = 0; fadeIn = 0; concealed = 0;
    }
    // Real audio: apply any pending fade-in (in place) and remember the last 24 ms.
    void keepReal(const int16_t* d, size_t n) {
        size_t frames = n / 2;
        if (fadeIn) {
            int16_t* w = const_cast<int16_t*>(d);
            size_t done = FADE_IN - fadeIn;
            for (size_t i = 0; i < frames && fadeIn; i++, fadeIn--, done++) {
                float g = (float)done / FADE_IN;
                w[2 * i] = (int16_t)(w[2 * i] * g); w[2 * i + 1] = (int16_t)(w[2 * i + 1] * g);
            }
        }
        if (frames >= (size_t)FRAME) {
            std::memcpy(last, d + (frames - FRAME) * 2, FRAME * 4); lastN = FRAME;
        } else {
            size_t keep = std::min<size_t>(lastN, FRAME - frames);
            std::memmove(last, last + (lastN - keep) * 2, keep * 4);
            std::memcpy(last + keep * 2, d, frames * 4);
            lastN = keep + frames;
        }
    }
    void conceal(size_t frames) {
        if (frames > 48000) frames = 48000;     // never more than 1 s at once
        std::vector<int16_t> out(frames * 2, 0);
        if (lastN > 0) {
            // ping-pong through last[]: backwards from its end, then forwards, ...
            size_t idx = lastN - 1; int dir = -1;
            size_t n = std::min(frames, FADE_OUT);
            for (size_t i = 0; i < n; i++) {
                float g = 1.0f - (float)i / FADE_OUT;
                out[2 * i] = (int16_t)(last[2 * idx] * g); out[2 * i + 1] = (int16_t)(last[2 * idx + 1] * g);
                if (dir < 0) { if (idx == 0) dir = 1; else idx--; }
                else { if (idx + 1 >= lastN) dir = -1; else idx++; }
            }
        }
        concealed += (int64_t)out.size();
        pcm.putDataIntoBuffer(out.data(), (int32_t)out.size());
        fadeIn = FADE_IN;
    }
};

// Receiver options. FFT window "Earliest Peak With Binning", coarse corrector on
// (CorrelatePRS), no TII, as in the welle.io 2.4 app on the Pi (user's settings 10 Dec);
// the FFT placement made no measurable difference offline.
static RadioReceiverOptions dabOptions() {
    RadioReceiverOptions o;
    o.fftPlacementMethod = FFTPlacementMethod::EarliestPeakWithBinning;
    o.disableCoarseCorrector = false;
    o.freqsyncMethod = FreqsyncMethod::CorrelatePRS;
    o.decodeTII = false;
    // Offline test on the build 27 IQ capture (Heart London, 12C): FIB CRC failures
    // 14% with differential demodulation, 7-8% with coherent (any FFT placement).
    o.demodulationMethod = DemodulationMethod::Coherent;
    return o;
}

static Player g_player;
static std::string g_dumpDir;
static std::unique_ptr<RadioReceiver> g_rx;
static std::mutex g_playLock;
static Service g_service(0);             // the service playing (for announcements)
static int g_ownSubCh = -1;              // its audio subchannel
static int g_audioSubCh = -1;            // subchannel being decoded (differs during an announcement)
static std::chrono::steady_clock::time_point g_playStart;
static bool g_spiStarted = false;
static int g_spiTries = 0;

// ---- Station logos (SPI, ETSI TS 102 818) ---------------------------------------
// Logos arrive in several sizes; the best one per service goes to <logoDir>/<sid hex>.img
// (square preferred, largest up to 600 px). Kotlin shows it while the station plays.
class LogoSink : public DataServiceHandlerInterface {
public:
    std::string dir;
    std::atomic<int> version{0};
    std::mutex lock;
    std::unordered_map<uint32_t, int> best;   // sid -> score of the saved logo
    // Bigger is better (the screen box is 240x180, so 320x240 is ideal); square gets a
    // small bonus. 32x32 -> 40, 128x128 -> 160, 320x240 -> 320, 600x600 -> 750.
    static int score(int w, int h) {
        if (w <= 0 || h <= 0) return 1;
        int side = std::min(std::max(w, h), 600);
        return w == h ? side * 5 / 4 : side;
    }
    static int score(const service_logo_t& l) { return score(l.width, l.height); }
    // Score of a logo saved earlier (PNG: size from the IHDR chunk), so a restart does not
    // let a small logo replace a bigger one.
    int savedScore(const std::string& path) {
        FILE* f = std::fopen(path.c_str(), "rb");
        if (!f) return 0;
        uint8_t b[24] = {0};
        size_t n = std::fread(b, 1, sizeof b, f);
        std::fclose(f);
        if (n < 24 || b[1] != 'P' || b[2] != 'N' || b[3] != 'G') return 1;
        int w = (b[16] << 24) | (b[17] << 16) | (b[18] << 8) | b[19];
        int h = (b[20] << 24) | (b[21] << 16) | (b[22] << 8) | b[23];
        return score(w, h);
    }
    void onServiceLogo(const service_logo_t& l) override {
        if (dir.empty() || l.data.empty()) return;
        uint32_t sid = l.sId & 0xFFFF;
        int sc = score(l);
        char name[32];
        std::snprintf(name, sizeof name, "/%x.img", sid);
        std::string path = dir + name, tmp = path + ".tmp";
        {
            std::lock_guard<std::mutex> g(lock);
            auto it = best.find(sid);
            int have = it != best.end() ? it->second : savedScore(path);
            if (have >= sc) { best[sid] = have; return; }
            best[sid] = sc;
        }
        FILE* f = std::fopen(tmp.c_str(), "wb");
        if (!f) return;
        std::fwrite(l.data.data(), 1, l.data.size(), f);
        std::fclose(f);
        std::rename(tmp.c_str(), path.c_str());
        version++;
        LOGI("dab logo %x: %dx%d %s %zu bytes", sid, l.width, l.height, l.mimeType.c_str(), l.data.size());
    }
};
static LogoSink g_logos;

void stopPlayCore() {
    std::lock_guard<std::mutex> lock(g_playLock);
    if (g_rx) { g_rx->stop(); g_rx.reset(); }
    g_player.clear();
    g_player.clearSlide();
    g_service = Service(0);
    g_ownSubCh = g_audioSubCh = -1;
    g_spiStarted = false;
    g_spiTries = 0;
}

static int audioSubChOf(const Service& s) {
    for (const auto& sc : g_rx->getComponents(s))
        if (sc.transportMode() == TransportMode::Audio) {
            auto sub = g_rx->getSubchannel(sc);
            if (sub.valid()) return sub.subChId;
        }
    return -1;
}

// Tuner already on the channel (Kotlin). Starts the receiver, waits for the
// service and starts its audio. Returns "" on success, else the reason.
static int g_rxFreq = 0;                 // channel g_rx is on

std::string playCore(int freqHz, uint32_t sid) {
    // Same ensemble and the receiver still running: just switch the service, so the
    // receiver (and the slow SPI logo carousel) carries on.
    {
        std::lock_guard<std::mutex> lock(g_playLock);
        if (g_rx && g_rxFreq == freqHz) {
            g_cancel = false;
            Service found(0);
            bool ok = waitFor([&] {
                for (const auto& s : g_rx->getServiceList())
                    if (s.serviceId == sid && g_rx->serviceHasAudioComponent(s)) { found = s; return true; }
                return false;
            }, 5000);
            if (ok && g_rx->playSingleProgramme(g_player, "", found)) {
                g_player.clear();
                g_player.clearSlide();
                g_service = found;
                g_ownSubCh = g_audioSubCh = audioSubChOf(found);
                LOGI("dab service %s: switched within the ensemble (receiver kept)", hex(sid).c_str());
                return "";
            }
        }
    }
    stopPlayCore();
    std::lock_guard<std::mutex> lock(g_playLock);
    g_cancel = false;
    g_ctl.clear();
    g_input.setFrequency(freqHz);
    g_input.reset();
    g_input.dropped = 0;
    g_rx = std::make_unique<RadioReceiver>(g_ctl, g_input, dabOptions());
    g_rx->restart(false);
    g_rxFreq = freqHz;
    Service found(0);
    bool ok = waitFor([&] {
        for (const auto& s : g_rx->getServiceList())
            if (s.serviceId == sid && g_rx->serviceHasAudioComponent(s)) { found = s; return true; }
        return false;
    }, 15000);
    if (!ok) {
        char why[120];
        std::snprintf(why, sizeof why, "service %s not found (sync %d, fib %d/%d)", hex(sid).c_str(),
                      g_ctl.signal.load(), g_ctl.fibOk.load(), g_ctl.fibBad.load());
        g_rx->stop(); g_rx.reset();
        return why;
    }
    // TEST: raw MP2 / AAC subchannel to <dumpDir>/dab.mp2, decoded audio to dab.wav
    std::string dump;
    if (!g_dumpDir.empty()) {
        g_player.openWav(g_dumpDir + "/dab.wav");
        dump = g_dumpDir + "/dab.mp2";
    }
    if (!g_rx->playSingleProgramme(g_player, dump, found)) {
        g_rx->stop(); g_rx.reset();
        return "no audio subchannel";
    }
    g_service = found;
    g_ownSubCh = g_audioSubCh = audioSubChOf(found);
    {   // diagnostics: which data applications (FIG 0/13) the service announces
        std::string apps;
        for (const auto& sc : g_rx->getComponents(found))
            for (const auto& ua : sc.userApplications) { char t[24]; std::snprintf(t, sizeof t, " 0x%03X", ua.type); apps += t; }
        LOGI("dab service %s: audio subchannel %d, user apps:%s (0x002 = slideshow), spi components %zu",
             hex(sid).c_str(), g_ownSubCh, apps.empty() ? " none" : apps.c_str(), g_rx->getSpiComponents().size());
    }
    g_playStart = std::chrono::steady_clock::now();
    return "";
}

JNI(jstring, play)(JNIEnv* env, jobject, jint freqHz, jint sid) {
    return env->NewStringUTF(playCore(freqHz, (uint32_t)sid).c_str());
}

JNI(void, stopPlay)(JNIEnv*, jobject) { stopPlayCore(); }

// Announcements of the service playing: {ASu flags, active ASw flags, subchannel carrying
// the announcement (-1 none), own subchannel, subchannel being decoded}. Never blocks:
// zeros while play() is starting a station.
JNI(jintArray, announcements)(JNIEnv* env, jobject) {
    jint r[5] = {0, 0, -1, -1, -1};
    std::unique_lock<std::mutex> lock(g_playLock, std::try_to_lock);
    if (lock.owns_lock() && g_rx && g_service.serviceId) {
        uint16_t active = 0; int sub = -1;
        r[0] = g_rx->getAnnouncements(g_service.serviceId, 3000, active, sub);
        r[1] = active; r[2] = sub; r[3] = g_ownSubCh; r[4] = g_audioSubCh;
    }
    jintArray a = env->NewIntArray(5);
    env->SetIntArrayRegion(a, 0, 5, r);
    return a;
}

// Decode the audio of subchannel subCh (an announcement on another service), or the
// service's own audio again when subCh < 0. Returns false if no service uses subCh.
JNI(jboolean, switchAudio)(JNIEnv*, jobject, jint subCh) {
    std::lock_guard<std::mutex> lock(g_playLock);
    if (!g_rx || !g_service.serviceId) return false;
    if (subCh < 0 || subCh == g_ownSubCh) {
        if (g_audioSubCh == g_ownSubCh) return true;
        bool ok = g_rx->playSingleProgramme(g_player, "", g_service);
        if (ok) g_audioSubCh = g_ownSubCh;
        LOGI("dab audio back to own subchannel %d: %s", g_ownSubCh, ok ? "ok" : "failed");
        return ok;
    }
    for (const auto& s : g_rx->getServiceList()) {
        if (audioSubChOf(s) != subCh) continue;
        bool ok = g_rx->playSingleProgramme(g_player, "", s);
        if (ok) g_audioSubCh = subCh;
        LOGI("dab audio to subchannel %d (%s): %s", subCh, s.serviceLabel.fig1_label_utf8().c_str(), ok ? "ok" : "failed");
        return ok;
    }
    LOGI("dab audio: no service on subchannel %d", subCh);
    return false;
}

JNI(void, setLogoDir)(JNIEnv* env, jobject, jstring dir) {
    const char* c = env->GetStringUTFChars(dir, nullptr);
    g_logos.dir = c;
    env->ReleaseStringUTFChars(dir, c);
}

// Called every 0.5 s while DAB plays: starts SPI (logo) decoding once the ensemble's
// SPI components are known (tried from 3 s after play, every 5 s, up to 60 s).
// Returns the logo version (changes when a logo file was written).
JNI(jint, pollExtras)(JNIEnv*, jobject) {
    std::unique_lock<std::mutex> lock(g_playLock, std::try_to_lock);
    if (lock.owns_lock() && g_rx && g_service.serviceId && !g_spiStarted && g_spiTries < 12 && !g_logos.dir.empty()) {
        auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
            std::chrono::steady_clock::now() - g_playStart).count();
        if (ms >= 3000 + 5000 * g_spiTries) {
            g_spiTries++;
            size_t n = g_rx->startSpiDecoding(g_logos);
            if (n > 0) g_spiStarted = true;
            LOGI("dab spi: %zu subchannel(s) decoding (try %d)", n, g_spiTries);
        }
    }
    return g_logos.version.load();
}

JNI(jint, slideVersion)(JNIEnv*, jobject) { return g_player.slideVersion.load(); }

JNI(jbyteArray, slide)(JNIEnv* env, jobject) {
    std::lock_guard<std::mutex> g(g_player.slideLock);
    if (g_player.slide.empty()) return nullptr;
    jbyteArray a = env->NewByteArray((jsize)g_player.slide.size());
    env->SetByteArrayRegion(a, 0, (jsize)g_player.slide.size(), (const jbyte*)g_player.slide.data());
    return a;
}

// TEST: records `ms` of raw IQ to <dumpDir>/dab.iq (u8 I/Q pairs, 2.048 MS/s) and
// returns the average spectrum: 32 bins of 64 kHz from -1024 to +1024 kHz,
// in dB relative to the median of the 24 middle bins (the DAB block is +-768 kHz).
std::string captureCore(int ms) {
    size_t want = (size_t)2048000 * 2 * ms / 1000;
    g_input.startCapture(want);
    waitFor([] { return !g_input.capActive.load(); }, ms + 3000);
    std::vector<uint8_t> d;
    { std::lock_guard<std::mutex> l(g_input.capLock); d.swap(g_input.cap); g_input.capActive = false; }
    if (d.size() < 2 * 1024 * 8) return "capture failed";
    if (!g_dumpDir.empty()) {
        FILE* f = std::fopen((g_dumpDir + "/dab.iq").c_str(), "wb");
        if (f) { std::fwrite(d.data(), 1, d.size(), f); std::fclose(f); }
    }
    const int N = 1024;
    fft::kiss_fft_cfg cfg = fft::kiss_fft_alloc(N, 0, nullptr, nullptr);
    std::vector<fft::kiss_fft_cpx> in(N), out(N);
    std::vector<double> pw(N, 0.0), win(N);
    for (int i = 0; i < N; i++) win[i] = 0.5 - 0.5 * std::cos(2 * M_PI * i / N);
    int blocks = 0;
    for (size_t off = 0; off + 2 * N <= d.size(); off += 2 * N, blocks++) {
        for (int i = 0; i < N; i++) {
            in[i].r = (float)((d[off + 2 * i] - 127.5) / 128.0 * win[i]);
            in[i].i = (float)((d[off + 2 * i + 1] - 127.5) / 128.0 * win[i]);
        }
        fft::kiss_fft(cfg, in.data(), out.data());
        for (int i = 0; i < N; i++) pw[i] += (double)out[i].r * out[i].r + (double)out[i].i * out[i].i;
    }
    kiss_fft_free(cfg);
    // bins: FFT index k -> frequency (k < N/2 ? k : k - N) * 2000 Hz
    double bin[32] = {0};
    for (int k = 0; k < N; k++) {
        int f = k < N / 2 ? k : k - N;            // -512..511
        int b = (f + 512) / 32;                    // 0..31, 32 FFT bins = 64 kHz each
        if (f >= -2 && f <= 2) continue;           // skip the DC spike
        bin[b] += pw[k];
    }
    std::vector<double> mid(bin + 4, bin + 28);
    std::sort(mid.begin(), mid.end());
    double ref = mid[mid.size() / 2] > 0 ? mid[mid.size() / 2] : 1;
    std::string r = "blocks " + std::to_string(blocks) + " dB:";
    char t[16];
    for (int b = 0; b < 32; b++) {
        std::snprintf(t, sizeof t, " %.0f", 10 * std::log10(std::max(bin[b], 1e-12) / ref));
        r += t;
        if (b == 3 || b == 27) r += " |";
    }
    return r;
}

JNI(jstring, captureIq)(JNIEnv* env, jobject, jint ms) {
    return env->NewStringUTF(captureCore(ms).c_str());
}

// TEST (gain sweep): measures the IQ level and decoder quality for ms milliseconds
// while playing, without disturbing the IQ ring buffer.
// "rms 0.301 clip 0.03% fib 560/70 (11.1% bad) snr 6.9"
JNI(jstring, sweepPoint)(JNIEnv* env, jobject, jint ms) {
    g_input.clearStats();
    int ok0 = g_ctl.fibOk, bad0 = g_ctl.fibBad;
    double snrSum = 0; int snrN = 0;
    for (int t = 0; t < ms; t += 100) {
        std::this_thread::sleep_for(milliseconds(100));
        snrSum += g_ctl.snr.load(); snrN++;
    }
    int ok = g_ctl.fibOk - ok0, bad = g_ctl.fibBad - bad0;
    double n = std::max<double>(1.0, (double)g_input.totalSamples.load());
    char out[160];
    std::snprintf(out, sizeof out, "rms %.3f clip %.2f%% fib %d/%d (%.1f%% bad) snr %.1f",
                  std::sqrt(g_input.sumSq.load() / n), 100.0 * g_input.clipped.load() / n,
                  ok, bad, 100.0 * bad / std::max(1, ok + bad), snrN ? snrSum / snrN : 0.0);
    return env->NewStringUTF(out);
}

JNI(void, setDumpDir)(JNIEnv* env, jobject, jstring dir) {
    const char* c = env->GetStringUTFChars(dir, nullptr);
    g_dumpDir = c;
    env->ReleaseStringUTFChars(dir, c);
}

// Copies up to out.length samples of 48 kHz stereo audio, scaled by volume.
// Waits until 300 ms are buffered before the first samples only: after that an empty
// buffer is normal (audio arrives in bursts; the AudioTrack holds the jitter buffer).
JNI(jint, readAudio)(JNIEnv* env, jobject, jshortArray out, jfloat volume) {
    int avail = g_player.pcm.GetRingBufferReadAvailable();
    if (!g_player.primed) {
        if (avail < 48000 * 2 * 3 / 10) return 0;
        g_player.primed = true;
    }
    if (avail == 0) return 0;
    int n = std::min<int>(avail, env->GetArrayLength(out)) & ~1;
    std::vector<int16_t> tmp(n);
    n = g_player.pcm.getDataFromBuffer(tmp.data(), n) & ~1;
    if (volume < 0.999f) for (auto& v : tmp) v = (int16_t)(v * volume);
    env->SetShortArrayRegion(out, 0, n, tmp.data());
    return n;
}

// "DAB+ 48000 Hz | errors frame 0 aac 0 rs 0 | snr 7.1 | <dynamic label>"
JNI(jstring, playStatus)(JNIEnv* env, jobject) {
    std::string mode, dls;
    { std::lock_guard<std::mutex> l(g_player.textLock); mode = g_player.mode; dls = g_player.dls; }
    char buf[200];
    std::snprintf(buf, sizeof buf, "%s %d Hz|frame %d aac %d rs %d|snr %.1f|", mode.c_str(),
                  g_player.rate.load(), g_player.frameErrors.load(), g_player.aacErrors.load(),
                  g_player.rsErrors.load(), g_ctl.snr.load());
    return env->NewStringUTF((std::string(buf) + dls).c_str());
}

// TEST (screen refresh A/B test): {FIB ok total, FIB bad total, SNR x 10}.
JNI(jintArray, fibCounts)(JNIEnv* env, jobject) {
    jint v[3] = {g_ctl.fibOk.load(), g_ctl.fibBad.load(), (jint)std::lround(g_ctl.snr.load() * 10)};
    jintArray a = env->NewIntArray(3);
    env->SetIntArrayRegion(a, 0, 3, v);
    return a;
}

// Log only: "fib 98/2 | audio 98% buf 420 ms | iq 2048 kS/s fill 35 ms drop 0" (fib = FIB CRC ok/bad since the last call)
// audio % = decoded audio per second of wall time since the last call (100% = real time).
JNI(jstring, audioStats)(JNIEnv* env, jobject) {
    static int64_t lastNs = 0, lastProduced = 0, lastBytes = 0, lastConcealed = 0;
    static int lastFibOk = 0, lastFibBad = 0;
    int fibOk = g_ctl.fibOk, fibBad = g_ctl.fibBad;
    int dOk = fibOk - lastFibOk, dBad = fibBad - lastFibBad;
    if (dOk < 0 || dBad < 0) { dOk = fibOk; dBad = fibBad; }    // counters were cleared
    lastFibOk = fibOk; lastFibBad = fibBad;
    int64_t now = duration_cast<nanoseconds>(steady_clock::now().time_since_epoch()).count();
    int64_t prod = g_player.produced, bytes = g_input.totalSamples * 2, conc = g_player.concealed;
    // Counters cleared since the last call (station switch): count from zero, not negative.
    if (prod < lastProduced) lastProduced = 0;
    if (bytes < lastBytes) lastBytes = 0;
    if (conc < lastConcealed) lastConcealed = 0;
    double secs = lastNs ? (now - lastNs) / 1e9 : 0;
    double audioPct = secs > 0 ? 100.0 * (prod - lastProduced) / (secs * 96000.0) : 0;
    double iqRate = secs > 0 ? (bytes - lastBytes) / 2 / secs / 1e3 : 0;
    long long fillMs = (long long)((conc - lastConcealed) / 96);   // build 58: was always 0 (read after the update)
    lastNs = now; lastProduced = prod; lastBytes = bytes; lastConcealed = conc;
    char buf[200];
    std::snprintf(buf, sizeof buf, "fib %d/%d | audio %.0f%% fill-in %lld ms buf %d ms | iq %.0f kS/s fill %d ms drop %lld",
                  dOk, dBad, audioPct, fillMs, g_player.pcm.GetRingBufferReadAvailable() / 96,
                  iqRate, g_input.buf.GetRingBufferReadAvailable() / 4096, (long long)g_input.dropped.load());
    return env->NewStringUTF(buf);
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
    int firstFibMs = -1;
    {
        RadioReceiver rx(g_ctl, g_input, dabOptions());
        rx.restart(true);   // scan mode: reports signal presence quickly

        // Signal present or not: welle.io decides within about 5 frames (0.5 s).
        waitFor([] { return g_ctl.signal.load() != -1; }, 3000);
        // welle.io's signal detection also fires on some empty channels (build 19:
        // 28 false hits, all with 0 good FIBs), so a channel only counts once a
        // FIB has passed its CRC.
        // Build 42: the wait for the first good FIB was 4 s, which every empty channel
        // paid in full (34 of 38 channels in London). Ensembles found so far sent
        // their first good FIB well within that, so 2 s; fib1 in the log shows how long.
        auto tSig = std::chrono::steady_clock::now();
        bool fibSeen = g_ctl.signal.load() == 1 &&
                       waitFor([] { return g_ctl.fibOk.load() > 0; }, 2000);
        if (fibSeen) firstFibMs = (int)std::chrono::duration_cast<std::chrono::milliseconds>(
                std::chrono::steady_clock::now() - tSig).count();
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
            std::string list;   // audio services, one "SId<TAB>label" per line
            for (size_t i = 0; i < services.size(); i++) {
                const auto& s = services[i];
                result += (i ? "; '" : " '") + trim(s.serviceLabel.utf8_label()) + "' " + hex(s.serviceId);
                if (s.serviceId <= 0xFFFF && rx.serviceHasAudioComponent(s))
                    list += hex(s.serviceId) + "\t" + trim(s.serviceLabel.utf8_label()) + "\n";
            }
            result += ";;" + list;
        }
        rx.stop();
    }
    // Always report the input check, also for "no signal" (Kotlin: before the first ';;').
    char diag[200];
    std::snprintf(diag, sizeof diag, "%s sync %d snr %.1f fib %d/%d fib1 %d ms", g_input.stats().c_str(),
                  g_ctl.signal.load(), g_ctl.snr.load(), g_ctl.fibOk.load(), g_ctl.fibBad.load(), firstFibMs);
    return std::string(diag) + ";;" + result;
}

JNI(jstring, scanChannel)(JNIEnv* env, jobject, jint freqHz) {
    return env->NewStringUTF(scanChannelCore(freqHz).c_str());
}

// For host tests (not used by the app).
void pushCore(const uint8_t* d, int n) { g_input.push(d, n); }
